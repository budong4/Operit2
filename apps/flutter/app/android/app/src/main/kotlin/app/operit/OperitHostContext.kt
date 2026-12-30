package app.operit

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.floating_windows.FloatingWindowsPlugin
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor

/**
 * Shared process-level host bridge decoupling Core, overlays, TTS/STT, and direct actions
 * from MainActivity so voice wake can run completely headlessly without launching any Activity.
 */
class OperitHostContext(context: Context) {
    val appContext: Context = context.applicationContext
    val isExternalRuntime: Boolean get() = BuildConfig.OPERIT_EXTERNAL_RUNTIME
    val mainHandler: Handler = Handler(Looper.getMainLooper())

    @Volatile
    var activity: MainActivity? = null
        internal set

    @Volatile
    internal var primaryRouter: RuntimeMethodChannelRouter? = null

    private var pendingNotificationActivation: Map<String, String>? = null
    private var notificationActivationReceiverReady: Boolean = false

    fun runOnUiThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun liveActivity(): MainActivity? =
        activity?.takeIf { !it.isFinishing && !it.isDestroyed }

    fun requireActivity(reason: String): MainActivity =
        liveActivity() ?: throw IllegalStateException(reason)

    fun takeNotificationActivation(): Map<String, String>? {
        val activation = pendingNotificationActivation
        pendingNotificationActivation = null
        return activation
    }

    fun markNotificationActivationReceiverReady() {
        notificationActivationReceiverReady = true
        val activation = takeNotificationActivation() ?: return
        primaryRouter?.emitNotificationActivation(activation)
    }

    fun deliverLaunchActivation(activation: Map<String, String>) {
        runOnUiThread {
            val router = primaryRouter
            if (notificationActivationReceiverReady && router != null) {
                router.emitNotificationActivation(activation)
            } else {
                pendingNotificationActivation = activation
            }
        }
    }

    fun assistantOverlayShown() {
        runOnUiThread {
            liveActivity()?.assistantOverlayShown()
        }
    }
}

/**
 * Process-wide singleton hosting one reusable headless FlutterEngine + OwnerSystemCapabilityChannel.
 *
 * - VoiceAssistService starts and wakes this engine directly from a Service with ZERO Activity launch.
 * - MainActivity attaches to this same cached engine when the user explicitly opens the app icon.
 */
object OperitHeadlessHost {
    @Volatile
    private var hostContext: OperitHostContext? = null

    @Volatile
    private var runtimeHost: AndroidRuntimeHost? = null

    @Volatile
    private var ownerSystem: OwnerSystemCapabilityChannel? = null

    @Volatile
    private var mainEngine: FlutterEngine? = null

    @Volatile
    private var mainRouter: RuntimeMethodChannelRouter? = null

    @Volatile
    private var nativeCrashChannel: NativeCrashChannel? = null

    @Volatile
    private var incomingFileChannel: IncomingFileChannel? = null

    @Synchronized
    fun context(context: Context): OperitHostContext {
        return hostContext ?: OperitHostContext(context).also { hostContext = it }
    }

    @Synchronized
    fun ensureRuntimeHost(context: Context): AndroidRuntimeHost {
        return runtimeHost ?: AndroidCoreRuntime.get(context.applicationContext).also {
            runtimeHost = it
        }
    }

    @Synchronized
    fun ensureOwnerSystem(context: Context): OwnerSystemCapabilityChannel {
        val host = context(context)
        val runtime = ensureRuntimeHost(context)
        return ownerSystem ?: OwnerSystemCapabilityChannel(host, runtime).also {
            ownerSystem = it
        }
    }

    /** Ensures the single process-wide primary FlutterEngine is running (must run on main thread). */
    @Synchronized
    fun ensureEngine(context: Context): FlutterEngine {
        val existing = mainEngine
        if (existing != null) return existing

        val host = context(context)
        val runtime = ensureRuntimeHost(context)
        val owner = ensureOwnerSystem(context)

        val loader = FlutterInjector.instance().flutterLoader()
        loader.startInitialization(host.appContext)
        loader.ensureInitializationComplete(host.appContext, null)

        val engine = FlutterEngine(host.appContext)
        FloatingWindowsPlugin.setEngineConfigurer { childEngine ->
            val childRouter = RuntimeMethodChannelRouter(host, runtime, owner)
            childRouter.configure(childEngine.dartExecutor.binaryMessenger)
            childEngine.addEngineLifecycleListener(object : FlutterEngine.EngineLifecycleListener {
                override fun onPreEngineRestart() {}
                override fun onEngineWillDestroy() {
                    childRouter.clear()
                }
            })
        }

        val router = RuntimeMethodChannelRouter(host, runtime, owner)
        router.configure(engine.dartExecutor.binaryMessenger)
        host.primaryRouter = router

        val crash = NativeCrashChannel(host.appContext)
        crash.configure(engine.dartExecutor.binaryMessenger)
        nativeCrashChannel = crash

        incomingFileChannel = IncomingFileChannel(host, engine.dartExecutor.binaryMessenger)

        engine.dartExecutor.executeDartEntrypoint(
            DartExecutor.DartEntrypoint(loader.findAppBundlePath(), "main"),
        )
        engine.lifecycleChannel.appIsResumed()

        mainRouter = router
        mainEngine = engine
        return engine
    }

    fun attachActivity(activity: MainActivity) {
        val host = context(activity.applicationContext)
        host.activity = activity
        mainRouter?.attachActivity(activity)
    }

    fun detachActivity(activity: MainActivity) {
        val host = hostContext ?: return
        if (host.activity === activity) {
            mainRouter?.detachActivity(activity)
            host.activity = null
        }
    }

    fun incomingFileChannel(context: Context): IncomingFileChannel {
        ensureEngine(context)
        return checkNotNull(incomingFileChannel)
    }

    fun router(): RuntimeMethodChannelRouter? = mainRouter

    /** Triggers the system voice assistant overlay completely headlessly without launching MainActivity. */
    fun triggerSilentSystemAssistant(context: Context) {
        val host = context(context)
        host.runOnUiThread {
            val engine = ensureEngine(host.appContext)
            engine.lifecycleChannel.appIsResumed()
            host.deliverLaunchActivation(mapOf("type" to "system_assistant"))
        }
    }

    fun handleRuntimeHostRequest(context: Context, methodName: String, payloadJson: String): String {
        return ensureOwnerSystem(context).handleRuntimeHostRequest(methodName, payloadJson)
    }
}
