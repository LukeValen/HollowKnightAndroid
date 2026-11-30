using System;
using System.IO;
using UnityEngine;
using UnityEngine.SceneManagement;

namespace HollowKnightPatches
{
    // Records every achievement the game awards, one key per line, so the
    // launcher can forward them to Steam. Touches nothing else: no saves, no
    // online subsystem.
    public sealed class HkAchievementBridge : MonoBehaviour
    {
        const string Tag = "[HK Achievements] ";
        const string FileName = "achievements-pending.txt";
        static bool bootstrapped;
        AchievementHandler subscribed;

        [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.AfterSceneLoad)]
        public static void Bootstrap()
        {
            if (bootstrapped) return;
            bootstrapped = true;
            var go = new GameObject("HollowKnight.AchievementBridge");
            DontDestroyOnLoad(go);
            go.hideFlags = HideFlags.HideAndDontSave;
            go.AddComponent<HkAchievementBridge>();
        }

        void Awake() { UnityEngine.SceneManagement.SceneManager.sceneLoaded += OnSceneLoaded; }
        void Start() { Attach(); }
        void OnSceneLoaded(Scene scene, LoadSceneMode mode) { Attach(); }

        void Attach()
        {
            try
            {
                var handlers = Resources.FindObjectsOfTypeAll<AchievementHandler>();
                var current = (handlers != null && handlers.Length > 0) ? handlers[0] : null;
                if (current == null || current == subscribed) return;
                Detach();
                subscribed = current;
                subscribed.AwardAchievementEvent += OnAwarded;
                Debug.Log(Tag + "subscribed to award events");
            }
            catch (Exception e)
            {
                Debug.LogWarning(Tag + "attach failed: " + e);
            }
        }

        void Detach()
        {
            try
            {
                if (subscribed != null) subscribed.AwardAchievementEvent -= OnAwarded;
            }
            catch (Exception) { }
            subscribed = null;
        }

        static void OnAwarded(string key)
        {
            try
            {
                string path = Path.Combine(Application.persistentDataPath, FileName);
                File.AppendAllText(path, key + "\n");
                Debug.Log(Tag + "awarded: " + key + " -> " + path);
            }
            catch (Exception e)
            {
                Debug.LogWarning(Tag + "could not record " + key + ": " + e);
            }
        }

        void OnDestroy()
        {
            UnityEngine.SceneManagement.SceneManager.sceneLoaded -= OnSceneLoaded;
            Detach();
            bootstrapped = false;
        }
    }
}
