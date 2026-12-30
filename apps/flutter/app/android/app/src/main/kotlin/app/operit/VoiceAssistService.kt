package app.operit

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * XiaoAi-style Service entry point for system voice wake, power-key long press, and assist gestures.
 *
 * Started directly via startForegroundService / startService from OperitHyperWake (system_server)
 * or OperitVoiceInteractionSession — NEVER launches MainActivity or any trampoline Activity,
 * eliminating cold-start app launches and warm-start screen flashes.
 */
class VoiceAssistService : Service() {
    companion object {
        private const val TAG = "OperitVoiceAssistSvc"
        const val ACTION_TRIGGER_ASSISTANT = "app.operit.action.VOICE_ASSIST_SERVICE"
        const val EXTRA_WAKE_SOURCE = "operit_wake_source"
        private const val ACTION_RELEASE_FOREGROUND = "app.operit.action.VOICE_ASSIST_RELEASE_FGS"
        private const val CHANNEL_ID = "operit_voice_assist_host"
        private const val NOTIFICATION_ID = 4321
        private const val IDLE_TIMEOUT_MS = 45_000L

        @Volatile
        private var microphoneForegroundActive: Boolean = false

        @Volatile
        private var instance: VoiceAssistService? = null

        fun isMicrophoneForegroundActive(): Boolean = microphoneForegroundActive

        fun start(context: Context, source: String) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, VoiceAssistService::class.java).apply {
                action = ACTION_TRIGGER_ASSISTANT
                putExtra(EXTRA_WAKE_SOURCE, source)
            }
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (error: Throwable) {
                Log.w(TAG, "startForegroundService failed for source=$source, trying startService", error)
                try {
                    appContext.startService(intent)
                } catch (fallbackError: Throwable) {
                    Log.e(TAG, "startService failed for source=$source", fallbackError)
                    OperitHeadlessHost.triggerSilentSystemAssistant(appContext)
                }
            }
        }

        fun releaseMicrophoneForeground(context: Context) {
            microphoneForegroundActive = false
            val active = instance
            if (active != null) {
                active.mainHandler.post { active.stopForegroundSession() }
                return
            }
            try {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, VoiceAssistService::class.java),
                )
            } catch (_: Throwable) {
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleTimeoutRunnable = Runnable { stopForegroundSession() }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action != ACTION_TRIGGER_ASSISTANT) {
            stopForegroundSession()
            return START_NOT_STICKY
        }

        promoteForegroundIfPossible()
        val source = intent.getStringExtra(EXTRA_WAKE_SOURCE) ?: "service"
        Log.i(TAG, "Zero-Activity voice wake received: source=$source micFgs=$microphoneForegroundActive")
        OperitHeadlessHost.triggerSilentSystemAssistant(applicationContext)

        mainHandler.removeCallbacks(idleTimeoutRunnable)
        mainHandler.postDelayed(idleTimeoutRunnable, IDLE_TIMEOUT_MS)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        stopForegroundSession()
    }

    private fun promoteForegroundIfPossible() {
        val hasMicPermission =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        val title = runCatching { getString(R.string.overlay_microphone) }.getOrDefault("Operit 语音助手")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, title, NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (hasMicPermission) {
                try {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                    )
                    microphoneForegroundActive = true
                    return
                } catch (error: Throwable) {
                    Log.w(TAG, "Microphone FGS promotion deferred, falling back to specialUse", error)
                }
            }
            try {
                val specialUseType = if (Build.VERSION.SDK_INT >= 34) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
                startForeground(NOTIFICATION_ID, notification, specialUseType)
            } catch (error: Throwable) {
                Log.w(TAG, "Foreground promotion skipped", error)
            }
            microphoneForegroundActive = false
        } else {
            try {
                startForeground(NOTIFICATION_ID, notification)
                microphoneForegroundActive = hasMicPermission
            } catch (error: Throwable) {
                Log.w(TAG, "Foreground promotion skipped", error)
                microphoneForegroundActive = false
            }
        }
    }

    private fun stopForegroundSession() {
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        microphoneForegroundActive = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(idleTimeoutRunnable)
        microphoneForegroundActive = false
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
