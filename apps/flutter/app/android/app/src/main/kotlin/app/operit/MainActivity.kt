package app.operit

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import androidx.core.view.WindowCompat
import app.operit.keep_alive.OperitKeepAlivePlugin
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    /** Selects the runtime fixed by this APK's build configuration. */
    val isExternalRuntime: Boolean get() = BuildConfig.OPERIT_EXTERNAL_RUNTIME

    companion object {
        private const val TAG = "OperitMainActivity"
        const val NOTIFICATION_ACTIVATION_EXTRA = "app.operit.notificationActivation"
        const val ACTION_VOICE_ASSIST = "app.operit.action.VOICE_ASSIST"
        @Volatile private var activeActivity: MainActivity? = null

        fun currentActivity(): MainActivity? = activeActivity
    }

    internal val documentPickerRequest = DocumentPickerRequest()
    private var visibleBeforeLaunch = false
    private var returnAfterAssist = false

    /** Reuses the process-wide headless FlutterEngine so voice wake and app UI share one warm instance. */
    override fun provideFlutterEngine(context: Context): FlutterEngine {
        return OperitHeadlessHost.ensureEngine(context.applicationContext)
    }

    /** Keeps the shared FlutterEngine alive in memory when MainActivity closes so voice wake stays instant. */
    override fun shouldDestroyEngineWithHost(): Boolean = false

    /** Restores the other task only after the requested system overlay has opened. */
    fun assistantOverlayShown() {
        if (!returnAfterAssist) return
        returnAfterAssist = false
        moveTaskToBack(true)
    }

    /** Triggers the system voice assistant overlay directly while staying in background (zero flash). */
    fun triggerSilentSystemAssistant() {
        runOnUiThread {
            returnAfterAssist = false
            OperitHeadlessHost.triggerSilentSystemAssistant(applicationContext)
        }
    }

    /** Cancels a pending return when the user leaves before the overlay is ready. */
    override fun onStop() {
        visibleBeforeLaunch = false
        returnAfterAssist = false
        super.onStop()
    }

    /** Initializes the runtime host while Flutter owns the system bar layout. */
    override fun onCreate(savedInstanceState: Bundle?) {
        // Flutter attaches the work notification listener during super.onCreate.
        clearRestoredActivation(intent, savedInstanceState != null)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        activeActivity = this
        OperitHeadlessHost.attachActivity(this)
        recordLaunchActivation(intent)
        OperitHeadlessHost.incomingFileChannel(applicationContext).receive(intent)
        requestHighestRefreshRate()
    }

    /** Refreshes host activity state without overriding Flutter system bars. */
    override fun onResume() {
        super.onResume()
        visibleBeforeLaunch = true
        activeActivity = this
        OperitHeadlessHost.attachActivity(this)
        requestHighestRefreshRate()
    }

    override fun onDestroy() {
        if (activeActivity === this) {
            activeActivity = null
        }
        OperitHeadlessHost.detachActivity(this)
        super.onDestroy()
    }

    /** Attaches MainActivity channels without re-running GeneratedPluginRegistrant on the shared engine. */
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        OperitHeadlessHost.attachActivity(this)
    }

    /** Detaches Activity-only channels while preserving the shared headless engine and active overlays. */
    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        OperitHeadlessHost.detachActivity(this)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        if (OperitHeadlessHost.router()?.onRequestPermissionsResult(requestCode, permissions, grantResults) == true) {
            return
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    /** Delivers document-picker results to platform channels that own the selected content stream. */
    @Deprecated("Deprecated in Android API 35")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (documentPickerRequest.onActivityResult(requestCode, resultCode, data)) return
        if (OperitHeadlessHost.router()?.onActivityResult(requestCode, resultCode) == true) {
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onNewIntent(intent: Intent) {
        clearRestoredActivation(intent, false)
        super.onNewIntent(intent)
        setIntent(intent)
        recordLaunchActivation(intent)
        OperitHeadlessHost.incomingFileChannel(applicationContext).receive(intent)
    }

    /** Rejects accidental local runtime creation from a module client process. */
    fun ensureHostEventRuntimeHandle(): Long {
        check(!isExternalRuntime) { "The module client does not own a local Core" }
        return OperitHeadlessHost.ensureRuntimeHost(applicationContext).ensureRuntimeHandle()
    }

    fun handleRuntimeHostRequest(methodName: String, payloadJson: String): String {
        return OperitHeadlessHost.handleRuntimeHostRequest(applicationContext, methodName, payloadJson)
    }

    private fun isAssistAction(action: String?): Boolean =
        action == Intent.ACTION_ASSIST || action == ACTION_VOICE_ASSIST

    /** Prevents task restoration from replaying a notification tap or assistant gesture. */
    private fun clearRestoredActivation(intent: Intent?, restoring: Boolean) {
        if (intent == null) return
        if (!restoring && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) return
        if (isAssistAction(intent.action)) intent.action = null
        intent.removeExtra(NOTIFICATION_ACTIVATION_EXTRA)
        OperitKeepAlivePlugin.clearWorkActivation(intent)
    }

    /** Routes assistant gestures without forwarding assist context or changing the selected chat. */
    private fun recordLaunchActivation(intent: Intent) {
        returnAfterAssist = isAssistAction(intent.action) && !visibleBeforeLaunch
        if (isAssistAction(intent.action)) {
            intent.action = null
            OperitHeadlessHost.context(applicationContext).deliverLaunchActivation(mapOf("type" to "system_assistant"))
            return
        }
        val encodedActivation = intent.getStringExtra(NOTIFICATION_ACTIVATION_EXTRA) ?: return
        intent.removeExtra(NOTIFICATION_ACTIVATION_EXTRA)
        val decoded = NotificationActivationCodec.decode(encodedActivation) { message, error ->
            Log.w(TAG, message, error)
        }
        if (decoded is NotificationActivationDecode.Accepted) {
            OperitHeadlessHost.context(applicationContext).deliverLaunchActivation(decoded.activation)
        }
    }

    private fun requestHighestRefreshRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        val display = currentDisplay() ?: return
        val currentMode = display.mode ?: return
        val preferredMode =
            display.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate }
                ?: return

        if (preferredMode.modeId == currentMode.modeId) {
            return
        }

        val attributes = window.attributes
        if (attributes.preferredDisplayModeId == preferredMode.modeId) {
            return
        }
        attributes.preferredDisplayModeId = preferredMode.modeId
        window.attributes = attributes
        Log.i(
            TAG,
            "Requested display mode ${preferredMode.physicalWidth}x${preferredMode.physicalHeight}@${preferredMode.refreshRate}Hz",
        )
    }

    @Suppress("DEPRECATION")
    private fun currentDisplay(): Display? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            windowManager.defaultDisplay
        }
    }
}
