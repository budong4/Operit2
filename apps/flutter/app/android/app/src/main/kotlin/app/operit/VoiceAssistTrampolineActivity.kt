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
            val source = intent?.getStringExtra(VoiceAssistService.EXTRA_WAKE_SOURCE) ?: "trampoline"
            VoiceAssistService.start(applicationContext, source)
        } finally {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
