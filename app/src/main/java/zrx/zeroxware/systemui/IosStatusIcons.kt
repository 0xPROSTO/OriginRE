package zrx.zeroxware.systemui

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.HookRouter
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.diagnosticMethod
import zrx.zeroxware.core.requireField
import zrx.zeroxware.island.LockIslandHook

/** Keep SystemUI's slots, accessibility descriptions, tint and animations. Only the artwork changes. */
internal object IosStatusIcons {
    const val SETTING = "zeroxware_ios_status_icons"
    private const val FEATURE = "IosStatusIcons"
    private const val BAR = "com.android.systemui.statusbar"
    private const val WIFI_BINDER = "$BAR.pipeline.wifi.ui.binder.WifiViewBinder\$bind"
    private const val SIGNAL = "com.vivo.systemui.statusbar.network.VivoMobileSignal"

    // A restart replaces all the slots together, including those that haven't changed in hours.
    private val enabled by lazy { SettingCache.on(SETTING) }
    private val installed = AtomicBoolean()

    fun install(loader: ClassLoader) {
        // SystemUI also loads resource-only package contexts with their own class loaders.
        if (!installed.compareAndSet(false, true)) return
        HookDiagnostics.guarded(FEATURE, "system icons") { systemIcons(loader) }
        HookDiagnostics.guarded(FEATURE, "initial VPN state") { restoreVpnSlot(loader) }
        HookDiagnostics.guarded(FEATURE, "VPN icon validation") { initialCapabilities(loader) }
        HookDiagnostics.guarded(FEATURE, "battery") { battery(loader) }
        HookDiagnostics.guarded(FEATURE, "control center battery") { controlCenterBattery(loader) }
        HookDiagnostics.guarded(FEATURE, "Wi-Fi") { wifi(loader, "$WIFI_BINDER\$updateTask\$1", "run") }
        HookDiagnostics.guarded(FEATURE, "Wi-Fi theme") { wifi(loader, "$WIFI_BINDER\$2", "onThemeChanged") }
        HookDiagnostics.guarded(FEATURE, "mobile") { mobile(loader) }
    }

    // SecurityController.addCallback doesn't replay a VPN that was already connected when
    // SystemUI restarted. The policy posts its own refresh to the main thread.
    private fun restoreVpnSlot(loader: ClassLoader) {
        val policy = HookDiagnostics.findClass("$BAR.phone.StatusBarSignalPolicy", false, loader)
        val update = policy.diagnosticMethod("onStateChanged")
        HookBridge.hookMethod(policy.diagnosticMethod("start"), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (enabled && param.throwable == null) update.invoke(param.thisObject)
            }
        })
    }

    // Android delivers capabilities before link properties. vivo drops that first update because
    // its per-network record is only created by onLinkPropertiesChanged. Replay the real callback
    // once the record exists, preserving the warning icon for genuinely unvalidated connections.
    private fun initialCapabilities(loader: ClassLoader) {
        val callback = HookDiagnostics.findClass("$BAR.policy.SecurityControllerImpl\$2", false, loader)
        val available = callback.diagnosticMethod("onAvailable", Network::class.java)
        val capabilities = callback.diagnosticMethod("onCapabilitiesChanged", Network::class.java, NetworkCapabilities::class.java)
        val link = callback.diagnosticMethod("onLinkPropertiesChanged", Network::class.java, LinkProperties::class.java)
        val lost = callback.diagnosticMethod("onLost", Network::class.java)
        // All four callbacks run on the connectivity thread. Forget the pair before replaying it.
        val pending = HashMap<Network, NetworkCapabilities?>()
        HookBridge.hookMethod(lost, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) { pending.remove(param.args[0] as Network) }
        })
        HookBridge.hookMethod(link, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val network = param.args[0] as Network
                val caps = pending.remove(network) ?: return
                if (param.throwable == null) capabilities.invoke(param.thisObject, network, caps)
            }
        })
        HookBridge.hookMethod(capabilities, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val network = param.args[0] as Network
                val caps = param.args[1] as NetworkCapabilities
                if (network in pending && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) pending[network] = caps
            }
        })
        HookBridge.hookMethod(available, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (enabled) pending[param.args[0] as Network] = null
            }
        })
    }

    private fun systemIcons(loader: ClassLoader) {
        val view = HookDiagnostics.findClass("$BAR.StatusBarIconView", false, loader)
        val status = HookDiagnostics.findClass("com.android.internal.statusbar.StatusBarIcon", false, loader)
        val icon = status.requireField("icon")
        val notification = view.requireField("mNotification")
        HookBridge.hookMethod(view.diagnosticMethod("getIcon", status), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val original = param.result as? Drawable ?: return
                if (!enabled || notification.get(param.thisObject) != null) return
                val source = icon.get(param.args[0]) as? Icon ?: return
                if (source.type != Icon.TYPE_RESOURCE || source.resPackage != HookRouter.SYSTEMUI || source.resId == 0) return
                val resources = (param.thisObject as View).resources
                val name = resources.getResourceEntryName(source.resId)
                StatusGlyphs.system(resources, name, original)?.let { param.result = it }
            }
        })
    }

    private fun wifi(loader: ClassLoader, name: String, method: String) {
        val binder = HookDiagnostics.findClass(name, false, loader)
        val image = binder.requireField("\$iconView")
        val state = binder.requireField("\$iconState")
        val icon = state.type.requireField("icon")
        val activityIn = binder.requireField("\$activityInView")
        val activityOut = binder.requireField("\$activityOutView")
        val subscript = binder.requireField("\$wifiSubscript")
        HookBridge.hookMethod(binder.diagnosticMethod(method), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (!enabled || param.throwable != null) return
                val owner = param.thisObject
                val view = image.get(owner) as ImageView
                val id = icon.getInt(state.get(owner))
                val level = if (id == 0) null else when (view.resources.getResourceEntryName(id)) {
                    "vivo_wifi_signal_empty" -> 0
                    "vivo_wifi_signal_0", "vivo_wifi_signal_1" -> 1
                    "vivo_wifi_signal_2" -> 2
                    "vivo_wifi_signal_3" -> 3
                    else -> null
                }
                // A merged network has its own symbol. Leave the captive-portal warning intact too.
                if (level != null) StatusGlyphs.wifi(view, level)
                val alpha = if (level == null) 1f else 0f
                (activityIn.get(owner) as View).alpha = alpha
                (activityOut.get(owner) as View).alpha = alpha
                (subscript.get(owner) as View).alpha = alpha
            }
        })
    }

    private fun mobile(loader: ClassLoader) {
        val signal = HookDiagnostics.findClass(SIGNAL, false, loader)
        val container = HookDiagnostics.findClass("$BAR.phone.StatusIconContainer", false, loader)
        val wifi = HookDiagnostics.findClass("$BAR.pipeline.wifi.ui.view.ModernStatusBarWifiView", false, loader)
        val mobile = HookDiagnostics.findClass("$BAR.pipeline.mobile.ui.view.ModernStatusBarMobileView", false, loader)
        val visible = wifi.getMethod("isIconVisible")
        val ignored = container.requireField("mIgnoredSlots")
        val spacing = container.requireField("mIconSpacing")
        LockIslandHook.onRightEdge = StatusIslandFit::onEdge
        // The small network label normally occupies the top left of the bars. Reserve a separate
        // place for it only when the Wi-Fi slot is absent, before vivo measures the icon group.
        HookBridge.hookMethod(container.diagnosticMethod("onMeasure", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (!enabled) return
                val row = param.thisObject as ViewGroup
                val names = statusIds(row)
                // vivo measures and places the slots with mIconSpacing. The battery sits outside
                // this container, so its gap is the row's end padding instead.
                val gap = (4f * row.resources.displayMetrics.density).roundToInt()
                val bar = row.id == names.statusIcons && (row.parent as? View)?.id == names.systemIcons
                if (bar) StatusIslandFit.track(row)
                if (bar || row.id == names.qsLeft || row.id == names.qsRight || row.id == names.qsExtra) {
                    if (spacing.getInt(row) != gap) spacing.setInt(row, gap)
                    if (bar || row.id == names.qsRight) row.endGap(gap)
                }
                var hasWifi = false
                for (i in 0 until row.childCount) {
                    val child = row.getChildAt(i)
                    if (wifi.isInstance(child) && visible.invoke(child) == true && "wifi" !in (ignored.get(row) as Set<*>)) {
                        hasWifi = true
                        break
                    }
                }
                for (i in 0 until row.childCount) {
                    val child = row.getChildAt(i)
                    if (mobile.isInstance(child)) arrangeMobile(child, names, hasWifi, gap)
                }
                if (row.id == names.qsLeft) arrangeControlCenter(row, names, hasWifi, gap)
            }
        })
        HookBridge.hookMethod(signal.diagnosticMethod("setLevel", Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val level = param.args[0] as Int
                if (enabled && level in -1..4 && param.throwable == null) {
                    StatusGlyphs.cell(param.thisObject as ImageView, level.coerceAtLeast(0))
                }
            }
        })
        HookDiagnostics.guarded(FEATURE, "dual signal") {
            val level = signal.requireField("mDisplayLevel")
            val stacked = signal.requireField("mIsStacked")
            for (method in listOf("applyLevelInternal", "refreshStackedForTheme")) {
                HookBridge.hookMethod(signal.diagnosticMethod(method), object : DiagnosticHook() {
                    override fun afterSafe(param: MethodHookParam) {
                        val view = param.thisObject as ImageView
                        val bars = level.getInt(view)
                        if (!enabled || bars !in -1..4 || param.throwable != null) return
                        val row = if (!stacked.getBoolean(view)) 0 else when (view.resources.getResourceEntryName(view.id)) {
                            "vivo_stacked_mobile_row1" -> 1
                            "vivo_stacked_mobile_row2" -> 2
                            else -> return
                        }
                        StatusGlyphs.cell(view, bars.coerceAtLeast(0), row)
                    }
                })
            }
        }
    }

    private class StatusIds(view: View) {
        private val res = view.resources
        private fun id(name: String) = res.getIdentifier(name, "id", HookRouter.SYSTEMUI)
        val statusIcons = id("statusIcons")
        val systemIcons = id("system_icons")
        val qsLeft = id("vivo_split_qs_status_icons_left")
        val qsRight = id("vivo_split_qs_status_icons_right")
        val qsExtra = id("split_extra_icons")
        val qsBattery = id("vivo_split_qs_realbar_battery")
        val qsContainer = id("vivo_split_qs_status_icons_container")
        val qsGroups = IntArray(3) { id("mobile_group_${it + 1}") }
        val combo = id("mobile_combo")
        val type = id("mobile_type")
        val signal = id("mobile_signal")
        val activity = id("inout_container")
    }

    private var ids: StatusIds? = null
    private fun statusIds(view: View) = ids ?: StatusIds(view).also { ids = it }

    private fun View.endGap(gap: Int) {
        if (paddingEnd != gap) setPaddingRelative(paddingStart, paddingTop, gap, paddingBottom)
    }

    // Split QS moves the visible mobile views out of the icon row, next to the carrier labels.
    private fun arrangeControlCenter(row: View, names: StatusIds, hasWifi: Boolean, gap: Int) {
        var root = row.parent as? ViewGroup ?: return
        while (root.id != names.qsContainer) root = root.parent as? ViewGroup ?: return
        for (id in names.qsGroups) {
            val group = root.findViewById<ViewGroup>(id) ?: continue
            group.endGap(gap)
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child.id == names.combo) {
                    arrangeMobile(child, names, hasWifi, gap)
                } else if (child is android.widget.TextView || child.javaClass.name == "com.vivo.systemui.statusbar.network.VivoVolteIcon") {
                    val lp = child.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
                    if (lp.marginStart != gap) {
                        lp.marginStart = gap
                        child.layoutParams = lp
                    }
                }
            }
        }
    }

    // Let vivo apply the user's normal percentage style instead of forcing an extra text slot.
    private fun controlCenterBattery(loader: ClassLoader) {
        val meter = HookDiagnostics.findClass("com.android.systemui.battery.BatteryMeterView", false, loader)
        val mode = meter.requireField("mShowPercentMode")
        HookBridge.hookMethod(meter.diagnosticMethod("updateShowPercent"), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                if (!enabled) return
                val view = param.thisObject as View
                if (view.id == statusIds(view).qsBattery) mode.setInt(view, 0)
            }
        })
    }

    private fun arrangeMobile(view: View, names: StatusIds, hasWifi: Boolean, gap: Int) {
        val signal = view.findViewById<ImageView>(names.signal) ?: return
        val type = view.findViewById<ImageView>(names.type) ?: return
        val lp = type.layoutParams as? FrameLayout.LayoutParams ?: return
        val art = signal.drawable ?: return
        val label = type.drawable
        val height = art.intrinsicHeight
        if (height <= 0) return
        val width = if (hasWifi || label == null) 0 else
            (height * .81f * label.intrinsicWidth / label.intrinsicHeight.coerceAtLeast(1)).roundToInt()
        val margin = if (width == 0) 0 else art.intrinsicWidth + gap
        if (lp.width != width || lp.marginStart != margin || lp.height != height) {
            lp.width = width
            lp.height = height
            lp.marginStart = margin
            lp.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            type.layoutParams = lp
        }
        view.findViewById<View>(names.activity)?.let {
            if (it.layoutParams.width != 0) it.layoutParams = it.layoutParams.apply { this.width = 0 }
        }
    }

    private fun battery(loader: ClassLoader) {
        val type = HookDiagnostics.findClass("com.vivo.systemui.battery.VivoHorBatteryIconView", false, loader)
        val level = type.requireField("mBatteryLevel")
        val unknown = type.requireField("mIsBatteryStateUnknown")
        val tint = type.requireField("mTextColor")
        val charging = type.requireField("mInCharge")
        val saver = type.requireField("mIsPowerSave")
        val percent = type.requireField("mPercentInner")
        val layout = type.diagnosticMethod("getBatteryLayoutParams")
        HookBridge.hookMethod(type.diagnosticMethod("onDraw", Canvas::class.java), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                if (!enabled || unknown.getBoolean(view) || view.width <= 0 || view.height <= 0) return
                val value = level.getInt(view)
                if (value !in 0..100) return
                StatusBattery.draw(param.args[0] as Canvas, view.width, view.height, value, tint.getInt(view),
                    charging.getBoolean(view), saver.getBoolean(view), percent.getBoolean(view))
                param.result = null
            }
        })
        HookBridge.hookMethod(layout, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (!enabled) return
                val view = param.thisObject as View
                val params = param.result as? ViewGroup.LayoutParams ?: return
                params.width = StatusBattery.widthForHeight(StatusGlyphs.height(view.resources))
            }
        })
    }
}
