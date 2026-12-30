package app.operit

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class RuntimeMethodChannelRouter(
    private val hostContext: OperitHostContext,
    private val runtimeHost: AndroidRuntimeHost,
    ownerSystem: OwnerSystemCapabilityChannel,
) {
    private val coreLinkChannel = RuntimeCoreLinkChannel(runtimeHost)
    private val externalRuntimeChannel =
        if (hostContext.isExternalRuntime) ExternalRuntimeChannel(hostContext, runtimeHost) else null
    private val ownerSystemChannel = ownerSystem
    private var androidPlatformChannel: AndroidPlatformChannel? = null
    private var documentInputChannel: DocumentInputChannel? = null
    private var boundMessenger: BinaryMessenger? = null
    private var runtimeChannel: MethodChannel? = null

    fun configure(messenger: BinaryMessenger) {
        boundMessenger = messenger
        runtimeChannel = MethodChannel(messenger, "operit/runtime").also { channel ->
            channel.setMethodCallHandler { call, result ->
                when {
                    call.method == "recentCrashFiles" -> collectCrashFiles(hostContext.appContext, result)
                    externalRuntimeChannel?.handle(call, result) == true -> Unit
                    call.method == "notificationActivationInitial" ->
                        result.success(hostContext.takeNotificationActivation())
                    call.method == "beginOverlayMicrophone" ->
                        OverlayMicrophoneService.begin(hostContext.appContext, result)
                    call.method == "endOverlayMicrophone" -> {
                        OverlayMicrophoneService.end(hostContext.appContext)
                        result.success(null)
                    }
                    call.method == "assistantOverlayShown" -> {
                        hostContext.assistantOverlayShown()
                        result.success(null)
                    }
                    call.method == "notificationActivationReady" -> {
                        hostContext.markNotificationActivationReceiverReady()
                        result.success(null)
                    }
                    coreLinkChannel.handle(call, result) -> Unit
                    ownerSystemChannel.handle(call, result) -> Unit
                    androidPlatformChannel?.handle(call, result) == true -> Unit
                    handleHeadlessPlatformFallback(call, result) -> Unit
                    else -> result.notImplemented()
                }
            }
        }
        hostContext.liveActivity()?.let { attachActivity(it) }
    }

    /** Attaches MainActivity-scoped channels (settings dialogs, document picker) when UI opens. */
    fun attachActivity(activity: MainActivity) {
        val messenger = boundMessenger
        androidPlatformChannel?.clear()
        documentInputChannel?.clear()
        androidPlatformChannel = AndroidPlatformChannel(activity, runtimeHost)
        documentInputChannel = DocumentInputChannel(activity).also { channel ->
            if (messenger != null) {
                channel.attach(messenger)
            }
        }
    }

    /** Detaches MainActivity-scoped channels while keeping headless Core & overlay channels alive. */
    fun detachActivity(activity: MainActivity) {
        androidPlatformChannel?.clear()
        androidPlatformChannel = null
        documentInputChannel?.clear()
        documentInputChannel = null
    }

    fun clear() {
        androidPlatformChannel?.clear()
        androidPlatformChannel = null
        documentInputChannel?.clear()
        documentInputChannel = null
        runtimeChannel?.setMethodCallHandler(null)
        runtimeChannel = null
        boundMessenger = null
    }

    /** Emits one notification activation after Dart has installed its receiver. */
    fun emitNotificationActivation(activation: Map<String, String>) {
        hostContext.runOnUiThread {
            runtimeChannel?.invokeMethod("notificationActivation", activation)
        }
    }

    /** Routes Android permission results to the channel that owns the request. */
    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        if (ownerSystemChannel.onRequestPermissionsResult(requestCode)) return true
        return androidPlatformChannel?.onRequestPermissionsResult(requestCode, permissions, grantResults) == true
    }

    /** Delivers Android results to the owner of the uninstall or settings request. */
    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (ownerSystemChannel.onActivityResult(requestCode, resultCode)) return true
        if (androidPlatformChannel?.onActivityResult(requestCode) == true) return true
        return false
    }

    /** Handles read-only Android platform queries during headless startup before MainActivity opens. */
    private fun handleHeadlessPlatformFallback(call: MethodCall, result: MethodChannel.Result): Boolean {
        val appContext = hostContext.appContext
        when (call.method) {
            "androidRuntimePaths" -> {
                runtimeHost.runBackground {
                    try {
                        val response = runtimeHost.androidRuntimePathsMap()
                        hostContext.runOnUiThread { result.success(response) }
                    } catch (error: Throwable) {
                        hostContext.runOnUiThread { result.error("RUNTIME_BRIDGE_ERROR", error.message, null) }
                    }
                }
            }
            "hostOnboardingPermissionSnapshot" -> {
                val hostId = call.argument<String>("hostId")
                if (hostId != "android") {
                    result.error("INVALID_HOST", "Invalid onboarding host", null)
                    return true
                }
                fun req(id: String, granted: Boolean) = mapOf("id" to id, "status" to if (granted) "Satisfied" else "Missing")
                val notif = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                val loc = appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                val bt = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    (appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                        appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED)
                val ext = hostContext.isExternalRuntime
                result.success(
                    mapOf(
                        "android.fileManagement" to req("android.fileManagement", ext),
                        "android.notifications" to req("android.notifications", notif),
                        "android.appList" to req("android.appList", true),
                        "android.usageStats" to req("android.usageStats", false),
                        "android.writeSettings" to req("android.writeSettings", Settings.System.canWrite(appContext)),
                        "android.location" to req("android.location", loc),
                        "android.bluetooth" to req("android.bluetooth", bt),
                        "android.overlay" to req("android.overlay", Settings.canDrawOverlays(appContext)),
                        "android.defaultAssistant" to req("android.defaultAssistant", false),
                        "android.accessibility" to req("android.accessibility", ext),
                        "android.batteryOptimization" to req("android.batteryOptimization", ext),
                        "android.shizuku" to req("android.shizuku", ext),
                        "android.root" to req("android.root", ext || AndroidPrivilegeAuthorization.hasRootConsent(appContext)),
                    ),
                )
            }
            else -> return false
        }
        return true
    }
}
