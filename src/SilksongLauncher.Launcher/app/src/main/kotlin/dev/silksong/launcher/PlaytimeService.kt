package dev.silksong.launcher

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import dev.silksong.launcher.runtime.GameProcessInspector
import dev.silksong.launcher.runtime.GameProcessState
import `in`.dragonbra.javasteam.enums.EOSType
import `in`.dragonbra.javasteam.enums.EPersonaState
import `in`.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.handlers.steamapps.GamePlayedInfo
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.PlayingSessionStateCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.Stats
import `in`.dragonbra.javasteam.steam.handlers.steamuserstats.SteamUserStats
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val ACH_TIMEOUT_SECONDS = 25L
private const val ACH_RETRY_MS = 60000L

// Keeps a Steam session alive while the game runs: announces the app as
// "playing" (play time) and forwards achievements the game recorded in
// achievements-pending.txt.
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
            val ach = AchievementSync(this, s, appId)
            ach.sync()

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
            Thread.sleep(2000)
            if (blocked.get()) {
                LauncherLog.log("Playtime: another Steam session owns the playing state; not announcing")
            } else {
                try {
                    s.steamClient.getHandler(SteamFriends::class.java)?.setPersonaState(EPersonaState.Online)
                    LauncherLog.log("Playtime: Steam profile set to Online")
                } catch (e: Throwable) {
                    LauncherLog.log("Playtime: could not set Online", e)
                }
                a.notifyGamesPlayed(
                    listOf(GamePlayedInfo(gameId = appId.toLong(), processId = pid, ownerId = accountId, gameBuildId = 0)),
                    EOSType.AndroidUnknown,
                )
                announced = true
                LauncherLog.log("Playtime: announced AppID $appId playing (pid $pid)")
                updateNotification("Playing - Steam playtime active")
            }

            var misses = 0
            while (misses < 2) {
                Thread.sleep(POLL_MS)
                val state = GameProcessInspector.inspect(this, processName)
                misses = if (state == GameProcessState.INACTIVE) misses + 1 else 0
                ach.sync()
            }
            LauncherLog.log("Playtime: game process ended")
            ach.sync()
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

// Forwards achievement keys the game wrote to achievements-pending.txt.
private class AchievementSync(
    private val context: Context,
    private val session: SteamSession,
    private val appId: Int,
) {
    private data class Loc(val statId: Int, val bit: Int)

    private val unmatched = HashSet<String>()
    private var loggedSchema = false
    private var nextAttemptAt = 0L

    private fun file(): File? =
        context.getExternalFilesDir(null)?.let { File(it, "achievements-pending.txt") }

    private fun readPending(): List<String> {
        val f = file() ?: return emptyList()
        if (!f.isFile) return emptyList()
        return try {
            f.readLines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        } catch (t: Throwable) {
            LauncherLog.log("Achievements: could not read pending file", t)
            emptyList()
        }
    }

    private fun removeFromFile(done: Collection<String>) {
        val f = file() ?: return
        try {
            val keep = f.readLines().map { it.trim() }.filter { it.isNotEmpty() && it !in done }
            f.writeText(if (keep.isEmpty()) "" else keep.joinToString("\n") + "\n")
        } catch (t: Throwable) {
            LauncherLog.log("Achievements: could not update pending file", t)
        }
    }

    fun sync() {
        if (System.currentTimeMillis() < nextAttemptAt) return
        val toSend = readPending().filter { it !in unmatched }
        if (toSend.isEmpty()) return
        val handler = session.steamClient.getHandler(SteamUserStats::class.java)
        val steamId = session.steamClient.steamID
        if (handler == null || steamId == null) {
            LauncherLog.log("Achievements: Steam stats handler unavailable")
            nextAttemptAt = System.currentTimeMillis() + ACH_RETRY_MS
            return
        }
        try {
            val cb = handler.getUserStats(appId, steamId).toFuture().get(ACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (cb.result != EResult.OK) {
                LauncherLog.log("Achievements: getUserStats failed: ${cb.result}")
                nextAttemptAt = System.currentTimeMillis() + ACH_RETRY_MS
                return
            }
            val byName = HashMap<String, Loc>()
            val unlocked = HashSet<String>()
            val apiNames = ArrayList<String>()
            for (a in cb.getExpandedAchievements()) {
                val n = a.name?.takeIf { it.isNotBlank() } ?: continue
                apiNames.add(n)
                val enc = a.achievementId
                val stat = enc / 100
                val bit = enc % 100
                if (stat <= 0 || bit !in 0..31) continue
                val low = n.lowercase()
                byName[low] = Loc(stat, bit)
                if (a.isUnlocked) unlocked.add(low)
            }
            if (!loggedSchema) {
                loggedSchema = true
                LauncherLog.log("Achievements: Steam schema has ${apiNames.size} name(s): ${apiNames.joinToString(",")}")
            }
            val done = ArrayList<String>()
            val send = ArrayList<String>()
            for (k in toSend) {
                val low = k.lowercase()
                if (low in unlocked) {
                    done.add(k)
                    LauncherLog.log("Achievements: $k already unlocked on Steam")
                } else if (byName.containsKey(low)) {
                    send.add(k)
                } else {
                    unmatched.add(k)
                    LauncherLog.log("Achievements: '$k' not found in the Steam schema; keeping it pending")
                }
            }
            if (send.isNotEmpty()) {
                val masks = HashMap<Int, Int>()
                for (block in cb.achievementBlocks) {
                    var mask = 0
                    for (i in block.unlockTime.indices.take(32)) if (block.unlockTime[i] != 0) mask = mask or (1 shl i)
                    masks[block.achievementId] = mask
                }
                val changed = HashSet<Int>()
                for (k in send) {
                    val loc = byName.getValue(k.lowercase())
                    masks[loc.statId] = (masks[loc.statId] ?: 0) or (1 shl loc.bit)
                    changed.add(loc.statId)
                }
                val payload = changed.sorted().map { Stats(statId = it, statValue = masks.getValue(it)) }
                LauncherLog.log("Achievements: submitting ${send.joinToString()} in ${payload.size} stat block(s)")
                val r = handler.storeUserStats(appId, payload, steamId, steamId, cb.crcStats)
                    .toFuture().get(ACH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                LauncherLog.log("Achievements: Steam response=${r.result}, outOfDate=${r.statsOutOfDate}, failedValidation=${r.statsFailedValidation.size}")
                if (r.result == EResult.OK && !r.statsOutOfDate && r.statsFailedValidation.isEmpty()) {
                    done.addAll(send)
                    LauncherLog.log("Achievements: SUCCESS - Steam accepted ${send.joinToString()}")
                } else {
                    nextAttemptAt = System.currentTimeMillis() + ACH_RETRY_MS
                }
            }
            if (done.isNotEmpty()) removeFromFile(done)
        } catch (t: Throwable) {
            LauncherLog.log("Achievements: sync failed", t)
            nextAttemptAt = System.currentTimeMillis() + ACH_RETRY_MS
        }
    }
}
