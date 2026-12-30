package app.operit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log

/** Standard Android VoiceInteractionService so Operit2 appears as a full system digital assistant. */
class OperitVoiceInteractionService : VoiceInteractionService()

/** Creates lightweight sessions that hand off system assist triggers to Operit2's floating voice assistant. */
class OperitVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return OperitVoiceInteractionSession(this)
    }
}

private class OperitVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        try {
            val launchIntent = Intent(MainActivity.ACTION_VOICE_ASSIST).apply {
                component = ComponentName(context.packageName, VoiceAssistTrampolineActivity::class.java.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            context.startActivity(launchIntent)
        } catch (error: Exception) {
            Log.w(TAG, "Failed to launch Operit2 voice assistant from VoiceInteractionSession", error)
        } finally {
            hide()
        }
    }

    private companion object {
        const val TAG = "OperitVoiceSession"
    }
}
