package org.localsend.localsend_app

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel

/** Main-thread owner. A second Dart runtime would replace the in-flight Rust server. */
internal object ReceiverRuntime {
    private var current: FlutterEngine? = null
    private var activity: MainActivity? = null
    private var channel: MethodChannel? = null
    private var bound = false
    private var shareReady = false
    var ready = false
        private set
    val retained get() = ReceivingService.instance != null || ReceivingService.starting

    fun engine(context: Context): FlutterEngine {
        current?.let { return it }
        val app = context.applicationContext
        val engine = FlutterEngine(app)
        current = engine
        val files = AndroidFiles(app)
        val messenger = engine.dartExecutor.binaryMessenger
        MethodChannel(messenger, "org.localsend.localsend_app/localsend").setMethodCallHandler { call, result ->
            when (call.method) {
                "shareIntentReady" -> {
                    shareReady = true
                    activity?.onShareIntentReady()
                    result.success(null)
                }
                "pickDirectory", "pickFiles", "pickDirectoryPath", "openContentUri",
                "openGallery", "requestLocalNetworkPermission" ->
                    activity?.handleActivityCall(call, result)
                        ?: result.error("NO_ACTIVITY", "Open LocalSend to continue", null)
                else -> files.handle(call, result)
            }
        }
        channel = MethodChannel(messenger, "org.localsend.localsend_app/receiving").apply {
            setMethodCallHandler { call, result ->
                try {
                    when (call.method) {
                        "bind" -> {
                            bound = true
                            result.success(mapOf("attached" to (activity != null), "enabled" to retained))
                        }
                        "status" -> result.success(ReceivingSettings.status(app))
                        "enable" -> {
                            ReceivingService.enable(app, call.argument<Boolean>("temporary") == true)
                            result.success(null)
                        }
                        "disable" -> {
                            ReceivingService.disable(app)
                            result.success(null)
                        }
                        "boot" -> {
                            ReceivingSettings.boot(app, call.arguments == true)
                            result.success(null)
                        }
                        "batterySettings" -> result.success(BatterySettings.open(activity, call.arguments as String))
                        "settings" -> result.success(ReceivingSettings.open(app, call.arguments as String))
                        "ready" -> {
                            ready = call.arguments == true
                            ReceivingService.instance?.refresh()
                            result.success(null)
                        }
                        "failed" -> {
                            ReceivingService.instance?.failed()
                            result.success(null)
                        }
                        "request" -> result.success(ReceivingService.instance?.showRequest(
                            call.argument<String>("id")!!, call.argument<String>("sender")!!,
                            call.argument<Int>("count")!!, call.argument<Boolean>("message") == true
                        ) == true)
                        "dismiss" -> {
                            ReceivingService.instance?.dismiss(call.arguments as String)
                            result.success(null)
                        }
                        "transfer" -> {
                            ReceivingService.instance?.transfer(call.arguments as String?)
                            result.success(null)
                        }
                        "completed" -> {
                            ReceivingService.instance?.completed(call.arguments == true)
                            result.success(null)
                        }
                        else -> result.notImplemented()
                    }
                } catch (e: Exception) {
                    result.error("RECEIVING", e.message, null)
                }
            }
        }
        return engine
    }

    fun start(context: Context) {
        val engine = engine(context)
        if (!engine.dartExecutor.isExecutingDart) {
            engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
        } else {
            event("enabled")
        }
    }

    fun attach(host: MainActivity) {
        activity = host
        if (shareReady) host.onShareIntentReady()
        event("attached")
    }

    fun detach(host: MainActivity) {
        if (activity !== host) return
        activity = null
        event("detached")
        if (!retained) clear()
    }

    fun event(name: String, data: Any? = null) {
        if (bound) channel?.invokeMethod(name, data)
    }

    fun stopped() {
        ready = false
        if (activity != null || retained) {
            event("disabled")
            return
        }
        // Once detached, release the engine only after Dart has shut down its isolates.
        val old = current ?: return
        val messenger = channel
        val notify = bound && messenger != null
        clear()
        val handler = Handler(Looper.getMainLooper())
        var disposed = false
        val dispose = Runnable {
            if (!disposed) {
                disposed = true
                old.destroy()
            }
        }
        if (!notify) {
            handler.post(dispose)
            return
        }
        handler.postDelayed(dispose, 5000)
        messenger?.invokeMethod("disabled", null, object : MethodChannel.Result {
            override fun success(result: Any?) { handler.post(dispose) }
            override fun error(code: String, message: String?, details: Any?) { handler.post(dispose) }
            override fun notImplemented() { handler.post(dispose) }
        })
    }

    private fun clear() {
        current = null
        channel = null
        bound = false
        shareReady = false
        ready = false
    }
}
