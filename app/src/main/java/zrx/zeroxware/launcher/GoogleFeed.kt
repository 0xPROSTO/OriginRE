package zrx.zeroxware.launcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.os.Process
import android.os.RemoteException
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.diagnosticMethod

/**
 * Google's feed (Discover) on the −1 screen in place of vivo's Hiboard.
 *
 * vivo's launcher drives its −1 screen through `HiboardOverlayClient`, a fork of Google's launcher
 * client: it binds a service, hands it the launcher window's layout params and a callback, and
 * forwards the workspace scroll. The fork kept the codes of Google's first nine calls (startScroll
 * … openOverlay) but renamed the interface, added vivo's own calls, and measures the scroll both
 * ways in pixels of the −1 page instead of Google's share of it. A drag ends not with endScroll
 * but with `onScrollEvent` for the lifted finger, after which Hiboard settles the page itself:
 * Google gets its endScroll there, or the feed stays where the finger left it. The CN launcher has no Google
 * client of its own (`switchGoogle` is left over and nothing calls it).
 *
 * With [SETTING] on, the client binds the Google app's overlay service
 * (`com.android.launcher3.WINDOW_OVERLAY`) instead of Hiboard, and gets, in place of vivo's binder
 * proxy, a [Bridge] that speaks Google's protocol, with a [FeedCallback] binder that hands Google's
 * scroll and status back to vivo's callback. vivo lets the −1 page open only after Hiboard said
 * its data is ready (`hiboardDataPrepared`, otherwise a "preparing" toast); the bridge says so once
 * Google reports the overlay attached. A swipe back from the open feed is Google's alone: vivo
 * hears of it from Hiboard as `startScrollFromHiboard` / `endScrollFromHiboard`, which the bridge
 * makes up around Google's scroll. A drag from the launcher stays open on vivo's side until
 * Hiboard, having settled the page, calls `endScrollFromLauncher`: only then does the launcher
 * note whether the −1 page is shown and take the next drag as a new one (with startScroll). The
 * bridge makes that call up once Google has settled the feed after the lift. Hiboard-only calls
 * (widgets, scale, colours, the switch icon) do nothing.
 *
 * The service intent is read when the launcher builds its client: the setting applies after the
 * launcher restarts. The Google app serves its feed to system launchers; vivo's is one.
 */
internal object GoogleFeed {
    const val SETTING = "zeroxware_google_feed"

    private const val TAG = "GoogleFeed"
    private const val CLIENT = "com.vivo.jovi.remoteservice.launcherclient.HiboardOverlayClient"
    private const val OVERLAY = "com.vivo.jovi.remoteservice.launcherclient.ILauncherOverlay"
    private const val CALLBACK = "com.vivo.jovi.remoteservice.launcherclient.ILauncherOverlayCallback"

    private const val GOOGLE = "com.google.android.googlequicksearchbox"
    private const val ACTION = "com.android.launcher3.WINDOW_OVERLAY"
    private const val GOOGLE_OVERLAY = "com.google.android.libraries.launcherclient.ILauncherOverlay"
    private const val GOOGLE_CALLBACK = "com.google.android.libraries.launcherclient.ILauncherOverlayCallback"
    /** Client protocol and client version the launcher client of Google's library sends. */
    private const val PROTOCOL = 7
    private const val CLIENT_VERSION = 9

    // Google's ILauncherOverlay.
    private const val START_SCROLL = 1
    private const val ON_SCROLL = 2
    private const val END_SCROLL = 3
    private const val WINDOW_ATTACHED = 4
    private const val WINDOW_DETACHED = 5
    private const val CLOSE_OVERLAY = 6
    private const val ON_PAUSE = 7
    private const val ON_RESUME = 8
    private const val OPEN_OVERLAY = 9
    private const val WINDOW_ATTACHED_2 = 14
    private const val SET_ACTIVITY_STATE = 16
    // Google's ILauncherOverlayCallback.
    private const val SCROLL_CHANGED = 1
    private const val STATUS_CHANGED = 2

    /** closeOverlay option: animate. */
    private const val ANIMATE = 1
    /** Client options: show the overlay, and keep it warm (no hotword). */
    private const val OPTIONS = 1 or 4
    private const val STARTED = 1
    private const val RESUMED = 2
    /** vivo's `onScrollEvent` flag for the finger lifted off a drag (0 is the touch down). */
    private const val LIFTED = 2
    /** Overlay status bit: the feed is attached and may be shown. */
    private const val ATTACHED = 1

    private val installed = AtomicBoolean(false)
    @Volatile private var home: WeakReference<Activity>? = null
    /** The client of this launcher binds Google's service; only then are Google binders bridged. */
    @Volatile private var bound = false
    /** Google's `service.api.version`, read with the intent. */
    @Volatile private var api = 1
    private lateinit var overlayType: Class<*>
    private lateinit var scrollChanged: Method
    private lateinit var statusChanged: Method
    private lateinit var dataPrepared: Method
    private lateinit var startFromFeed: Method
    private lateinit var endFromFeed: Method
    private lateinit var endFromLauncher: Method

    fun install(loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val client = HookDiagnostics.findClass(CLIENT, false, loader)
        overlayType = HookDiagnostics.findClass(OVERLAY, false, loader)
        val stub = HookDiagnostics.findClass("$OVERLAY\$Stub", false, loader)
        val callback = HookDiagnostics.findClass(CALLBACK, false, loader)
        scrollChanged = callback.getMethod("overlayScrollChanged", Float::class.javaPrimitiveType)
        statusChanged = callback.getMethod("overlayStatusChanged", Int::class.javaPrimitiveType)
        dataPrepared = callback.getMethod("hiboardDataPrepared")
        startFromFeed = callback.getMethod("startScrollFromHiboard")
        endFromFeed = callback.getMethod("endScrollFromHiboard")
        endFromLauncher = callback.getMethod("endScrollFromLauncher", Int::class.javaPrimitiveType)

        // The intent is a field initialiser: the activity must be known before it runs.
        HookBridge.hookAllConstructors(client, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                (param.args.firstOrNull() as? Activity)?.let { home = WeakReference(it) }
            }
        })
        HookBridge.hookMethod(client.diagnosticMethod("getServiceIntent"), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                bound = false
                if (!SettingCache.on(SETTING)) return
                val context = home?.get() ?: HookDiagnostics.currentApplication() ?: return
                val intent = serviceIntent(context)
                val service = context.packageManager.resolveService(intent, PackageManager.GET_META_DATA)
                if (service == null) {
                    HookDiagnostics.event(TAG, "NOT_APPLIED", "the Google app has no feed service; Hiboard stays")
                    return
                }
                api = service.serviceInfo?.metaData?.getInt("service.api.version", 1) ?: 1
                bound = true
                param.result = intent
                HookDiagnostics.applied(TAG, "binds the Google feed, api $api")
            }
        })
        HookBridge.hookMethod(stub.diagnosticMethod("asInterface", IBinder::class.java), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (!bound) return
                val binder = param.args[0] as? IBinder ?: return
                val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull()
                if (descriptor != GOOGLE_OVERLAY) {
                    HookDiagnostics.event(TAG, "NOT_APPLIED", "overlay binder is $descriptor")
                    return
                }
                param.result = Proxy.newProxyInstance(overlayType.classLoader, arrayOf(overlayType), Bridge(binder, api))
                HookDiagnostics.applied(TAG, "Google feed connected")
            }
        })
        // The connection calls asInterface directly: compiled code may have it inlined.
        runCatching {
            val connection = client.getDeclaredField("mServiceConnection").type
            deoptimize(connection.getDeclaredMethod("onServiceConnected", android.content.ComponentName::class.java, IBinder::class.java))
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "deoptimize onServiceConnected", it) }
    }

    private fun serviceIntent(context: Context): Intent {
        val uri = Uri.parse("app://${context.packageName}:${Process.myUid()}").buildUpon()
            .appendQueryParameter("v", PROTOCOL.toString())
            .appendQueryParameter("cv", CLIENT_VERSION.toString())
            .build()
        return Intent(ACTION).setPackage(GOOGLE).setData(uri)
    }

    /** Width of the −1 page, the pixels vivo counts its scroll in. */
    private fun pageWidth(): Float {
        val activity = home?.get()
        val width = activity?.window?.decorView?.width ?: 0
        if (width > 0) return width.toFloat()
        val metrics = (activity ?: HookDiagnostics.currentApplication())?.resources?.displayMetrics
        return metrics?.widthPixels?.toFloat()?.takeIf { it > 0f } ?: 1f
    }

    /**
     * The launcher window's params as Google builds its feed window from them. vivo's launcher
     * window intercepts global drag and drop (`PRIVATE_FLAG_INTERCEPT_GLOBAL_DRAG_AND_DROP`),
     * which the system grants only with MANAGE_ACTIVITY_TASKS: the Google app's window with the
     * same flag is refused ("Adding window failed") and the feed never attaches. A copy without
     * the flags only the system may hold goes instead.
     */
    private fun forFeed(params: WindowManager.LayoutParams): WindowManager.LayoutParams {
        val copy = WindowManager.LayoutParams().apply { copyFrom(params) }
        runCatching {
            val type = WindowManager.LayoutParams::class.java
            val field = type.getField("privateFlags")
            var gated = 0
            for ((name, fallback) in GATED_FLAGS) gated = gated or (runCatching { type.getField(name).getInt(null) }.getOrNull() ?: fallback)
            val flags = field.getInt(copy)
            if (flags and gated != 0) field.setInt(copy, flags and gated.inv())
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "clear private window flags", it) }
        return copy
    }

    /** Private window flags the system grants only to privileged windows, with their AOSP values. */
    private val GATED_FLAGS = listOf(
        "PRIVATE_FLAG_INTERCEPT_GLOBAL_DRAG_AND_DROP" to (1 shl 31),
        "PRIVATE_FLAG_TRUSTED_OVERLAY" to (1 shl 29)
    )

    private fun deoptimize(method: Method) {
        de.robv.android.xposed.XposedBridge::class.java
            .getDeclaredMethod("deoptimizeMethod", java.lang.reflect.Member::class.java)
            .invoke(null, method)
    }

    private fun Parcel.writeTyped(value: Parcelable?) {
        if (value == null) writeInt(0) else {
            writeInt(1)
            value.writeToParcel(this, 0)
        }
    }

    /** vivo's `ILauncherOverlay`, answered by Google's overlay binder. */
    private class Bridge(private val remote: IBinder, private val api: Int) : InvocationHandler {
        private var state = STARTED
        /** A drag to the feed is under way: it began, its end has not been sent. */
        private var scrolling = false
        /** Kept while Google holds it. */
        private var callback: FeedCallback? = null

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val a = args ?: emptyArray()
            try {
                when (method.name) {
                    "asBinder" -> return remote
                    "hashCode" -> return System.identityHashCode(proxy)
                    "equals" -> return proxy === a.getOrNull(0)
                    "toString" -> return "GoogleFeed bridge $remote"
                    "startScroll" -> begin()
                    "onScroll" -> {
                        val pixels = a[0] as Float
                        // vivo skips startScroll while it still counts an earlier drag as open.
                        if (pixels > 0f) begin()
                        send(ON_SCROLL) { it.writeFloat((pixels / pageWidth()).coerceIn(0f, 1f)) }
                    }
                    "endScroll" -> release()
                    // vivo ends a drag with the finger's lift, not with endScroll: Hiboard settles itself.
                    "onScrollEvent" -> if (a[0] == LIFTED) release()
                    "windowAttached" -> attach(a[0], a[1])
                    "windowDetached" -> send(WINDOW_DETACHED) { it.writeInt(if (a[0] == true) 1 else 0) }
                    "closeOverlay" -> send(CLOSE_OVERLAY) { it.writeInt(a[0] as Int) }
                    "hideOverlay" -> send(CLOSE_OVERLAY) { it.writeInt(0) }
                    // Asked on Home with the −1 page shown: Hiboard closes itself there. The home
                    // key leaves it at that; the home gesture also closes it (closeOverlay).
                    // Saying "intercepted" would hand the home gesture to the app under it.
                    "getHomeExitIntercept" -> {
                        if (callback?.open == true) send(CLOSE_OVERLAY) { it.writeInt(ANIMATE) }
                        return false
                    }
                    "openOverlay" -> send(OPEN_OVERLAY) { it.writeInt(a[0] as Int) }
                    "onResume" -> activity(state or RESUMED)
                    "onPause" -> activity(state and RESUMED.inv())
                    "getHiboardScale" -> return 1f
                }
            } catch (e: RemoteException) {
                throw e
            } catch (e: Throwable) {
                // Anything else would reach vivo as UndeclaredThrowableException and crash the launcher.
                HookDiagnostics.event(TAG, "CALLBACK_ERROR", method.name, (e as? InvocationTargetException)?.targetException ?: e)
            }
            return idle(method.returnType)
        }

        private fun begin() {
            if (scrolling) return
            scrolling = true
            callback?.dragged()
            send(START_SCROLL)
        }

        /** Google settles the feed open or shut on endScroll; once per drag. */
        private fun release() {
            if (!scrolling) return
            scrolling = false
            callback?.lifted()
            send(END_SCROLL)
        }

        private fun attach(windowParams: Any?, vivoCallback: Any?) {
            val params = (windowParams?.let { runCatching { it.javaClass.getField("mLayoutParams").get(it) as? WindowManager.LayoutParams }.getOrNull() }
                ?: home?.get()?.window?.attributes)?.let(::forFeed)
            if (params == null || vivoCallback == null) {
                HookDiagnostics.event(TAG, "NOT_APPLIED", "window attach without ${if (params == null) "layout params" else "callback"}")
                return
            }
            val feed = FeedCallback(vivoCallback).also { callback = it }
            if (api < 3) {
                send(WINDOW_ATTACHED) {
                    it.writeTyped(params)
                    it.writeStrongBinder(feed)
                    it.writeInt(OPTIONS)
                }
            } else {
                val bundle = Bundle().apply {
                    putParcelable("layout_params", params)
                    (home?.get() ?: HookDiagnostics.currentApplication())?.resources?.configuration?.let { putParcelable("configuration", it) }
                    putInt("client_options", OPTIONS)
                }
                send(WINDOW_ATTACHED_2) {
                    it.writeTyped(bundle)
                    it.writeStrongBinder(feed)
                }
            }
            HookDiagnostics.applied(TAG, "window attached, api $api")
        }

        private fun activity(next: Int) {
            state = next
            if (api >= 4) send(SET_ACTIVITY_STATE) { it.writeInt(state) }
            else send(if (state and RESUMED != 0) ON_RESUME else ON_PAUSE)
        }

        private fun send(code: Int, write: (Parcel) -> Unit = {}) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(GOOGLE_OVERLAY)
                write(data)
                remote.transact(code, data, null, IBinder.FLAG_ONEWAY)
            } finally {
                data.recycle()
            }
        }

        /** What vivo's Hiboard-only calls get back: nothing, false, zero or an empty list. */
        private fun idle(type: Class<*>): Any? = when (type) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            Short::class.javaPrimitiveType -> 0.toShort()
            Byte::class.javaPrimitiveType -> 0.toByte()
            Char::class.javaPrimitiveType -> 0.toChar()
            List::class.java -> ArrayList<Any>()
            else -> null
        }
    }

    /**
     * Google's `ILauncherOverlayCallback`, handed on to vivo's callback: the scroll in pixels of
     * the −1 page, the status as is, and "data prepared" once the feed is attached. A scroll
     * that leaves the fully open feed is the user swiping back in Google's window: vivo is told
     * it starts and, when the feed is gone or open again, that it ended. A drag from the
     * launcher ends for vivo once Google has settled the feed after the lift: at either end, or
     * when Google stops reporting (a feed already at rest reports nothing).
     */
    private class FeedCallback(private val vivo: Any) : Binder() {
        private var last = 0f
        private var fromFeed = false
        private var prepared = false
        /** The launcher's drag: [IDLE], under the finger, or settling after the lift. */
        private var drag = IDLE
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        private val quiet = Runnable { settled() }
        /** The feed is fully open as Google last reported it. */
        val open: Boolean @Synchronized get() = last >= OPEN

        init {
            attachInterface(null, GOOGLE_CALLBACK)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                SCROLL_CHANGED -> {
                    data.enforceInterface(GOOGLE_CALLBACK)
                    scrolled(data.readFloat())
                }
                STATUS_CHANGED -> {
                    data.enforceInterface(GOOGLE_CALLBACK)
                    status(data.readInt())
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
            return true
        }

        @Synchronized
        fun dragged() {
            drag = DRAGGING
            main.removeCallbacks(quiet)
        }

        @Synchronized
        fun lifted() {
            drag = SETTLING
            main.removeCallbacks(quiet)
            main.postDelayed(quiet, QUIET_MS)
        }

        @Synchronized
        private fun scrolled(progress: Float) {
            val share = progress.coerceIn(0f, 1f)
            if (drag == IDLE && !fromFeed && last >= OPEN && share < OPEN) {
                fromFeed = true
                call(startFromFeed)
            }
            call(scrollChanged, share * pageWidth())
            // Gone, or back open after a swipe that fell short: either way the swipe is over.
            if (fromFeed && (share <= CLOSED || share >= OPEN)) {
                fromFeed = false
                call(endFromFeed)
            }
            last = share
            if (drag != SETTLING) return
            main.removeCallbacks(quiet)
            if (share >= OPEN || share <= CLOSED) settled() else main.postDelayed(quiet, QUIET_MS)
        }

        @Synchronized
        private fun settled() {
            if (drag != SETTLING) return
            drag = IDLE
            main.removeCallbacks(quiet)
            call(endFromLauncher, if (last >= OPEN) 1 else 0)
        }

        @Synchronized
        private fun status(value: Int) {
            HookDiagnostics.event(TAG, "STATUS", "overlay status $value")
            call(statusChanged, value)
            val attached = value and ATTACHED != 0
            if (attached && !prepared) call(dataPrepared)
            if (attached != prepared) HookDiagnostics.applied(TAG, if (attached) "feed attached" else "feed detached")
            prepared = attached
        }

        private fun call(method: Method, vararg args: Any) {
            runCatching { method.invoke(vivo, *args) }
                .onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", method.name, (it as? InvocationTargetException)?.targetException ?: it) }
        }

        private companion object {
            const val OPEN = 0.999f
            const val CLOSED = 0.001f
            const val IDLE = 0
            const val DRAGGING = 1
            const val SETTLING = 2
            /** Google reports the settling feed every frame; this long a pause means it is at rest. */
            const val QUIET_MS = 400L
        }
    }
}
