package dev.silksong.launcher

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import dev.silksong.launcher.runtime.GameProcessInspector
import dev.silksong.launcher.runtime.GameProcessState
import `in`.dragonbra.javasteam.enums.EOSType
import `in`.dragonbra.javasteam.steam.handlers.steamapps.GamePlayedInfo
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.PlayingSessionStateCallback
import java.util.concurrent.atomic.AtomicBoolean

// Keeps a Steam session alive while the game process runs and announces the
// app as "playing", so Steam counts the play time. Nothing else.
class PlaytimeService : Service() {

    companion object {
        const val EXTRA_APP_ID = "appId"
        const val EXTRA_PROCESS = "processName"
        private const val CHANNEL = "playtime"
        private const val NOTIF_ID = 4711
        private const val POLL_MS = 5000L
        private const val START_WAIT_MS = 90000L
    }

    private val running = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Steam playtime", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Hollow Knight")
            .setContentText(text)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("Connecting to Steam..."))
        val appId = intent?.getIntExtra(EXTRA_APP_ID, 0) ?: 0
        val processName = intent?.getStringExtra(EXTRA_PROCESS)
        if (appId == 0 || processName == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running.compareAndSet(false, true)) return START_NOT_STICKY
        Thread({ track(appId, processName) }, "playtime").start()
        return START_NOT_STICKY
    }

    private fun findPid(name: String): Int {
        val am = getSystemService(ActivityManager::class.java) ?: return 0
        return am.runningAppProcesses
            ?.firstOrNull { it.processName == name && it.pid != Process.myPid() }
            ?.pid ?: 0
    }

    private fun track(appId: Int, processName: String) {
        var session: SteamSession? = null
        var apps: SteamApps? = null
        var announced = false
        try {
            val creds = TokenStore(this).read()
            if (creds == null) {
                LauncherLog.log("Playtime: not signed in to Steam")
                return
            }
            val s = SteamSession()
            session = s
            val blocked = AtomicBoolean(false)
            s.subscribe(PlayingSessionStateCallback::class.java) { blocked.set(it.isPlayingBlocked) }
            s.logOn(creds)
            val a = s.steamClient.getHandler(SteamApps::class.java)
            if (a == null) {
                LauncherLog.log("Playtime: no SteamApps handler")
                return
            }
            apps = a
            val accountId = s.steamClient.steamID?.accountID?.toInt() ?: 0

            // Wait for the game process to exist (Unity can take a while to start).
            val deadline = System.currentTimeMillis() + START_WAIT_MS
            var pid = 0
            while (pid == 0 && System.currentTimeMillis() < deadline) {
                pid = findPid(processName)
                if (pid == 0) Thread.sleep(2000)
            }
            if (pid == 0) {
                LauncherLog.log("Playtime: game process never started")
                return
            }
            Thread.sleep(2000) // give a PlayingSessionState callback time to arrive
            if (blocked.get()) {
                LauncherLog.log("Playtime: another Steam session owns the playing state; not announcing")
                return
            }

            a.notifyGamesPlayed(
                listOf(GamePlayedInfo(gameId = appId.toLong(), processId = pid, ownerId = accountId, gameBuildId = 0)),
                EOSType.AndroidUnknown,
            )
            announced = true
            LauncherLog.log("Playtime: announced AppID $appId playing (pid $pid)")
            updateNotification("Playing - Steam playtime active")

            var misses = 0
            while (misses < 2) {
                Thread.sleep(POLL_MS)
                val state = GameProcessInspector.inspect(this, processName)
                misses = if (state == GameProcessState.INACTIVE) misses + 1 else 0
            }
            LauncherLog.log("Playtime: game process ended")
        } catch (t: Throwable) {
            LauncherLog.log("Playtime service failed", t)
        } finally {
            if (announced) {
                runCatching { apps?.notifyGamesPlayed(emptyList(), EOSType.AndroidUnknown) }
                    .onSuccess { LauncherLog.log("Playtime: cleared playing state") }
                    .onFailure { LauncherLog.log("Playtime: could not clear playing state", it) }
            }
            runCatching { session?.close() }
            running.set(false)
            stopSelf()
        }
    }
}
