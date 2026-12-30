package app.operit

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Invisible trampoline for system voice and assist triggers.
 *
 * When MainActivity is already alive in memory, delivers the system_assistant trigger
 * directly without foregrounding MainActivity (eliminating the main-UI flash and
 * desktop bounce). Falls back cleanly to launching MainActivity on cold start.
 */
class VoiceAssistTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val existing = MainActivity.currentActivity()
            if (existing != null && !existing.isFinishing && !existing.isDestroyed) {
                existing.triggerSilentSystemAssistant()
            } else {
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        action = MainActivity.ACTION_VOICE_ASSIST
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK
                                or Intent.FLAG_ACTIVITY_SINGLE_TOP
                                or Intent.FLAG_ACTIVITY_NO_ANIMATION,
                        )
                    },
                )
            }
        } finally {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
