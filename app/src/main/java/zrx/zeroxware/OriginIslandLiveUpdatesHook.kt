package zrx.zeroxware

import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import zrx.zeroxware.HookBridge as XposedBridge
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

class OriginIslandLiveUpdatesHook {
    fun install(classLoader: ClassLoader) {
        if (Build.VERSION.SDK_INT >= 37) {
            installForLoader(classLoader)
            hookClassLoaderDiscovery()
            return
        }
        if (overseasHooked.compareAndSet(false, true)) runCatching(::hookOverseasGate).onFailure(XposedBridge::log)
        hookLockIslandVisibility()
        installForLoader(classLoader)
        hookClassLoaderDiscovery()
        hookAlwaysExpanded(classLoader)
    }

    private fun installForLoader(classLoader: ClassLoader) {
        synchronized(hookedLoaders) {
            if (hookedLoaders.containsKey(classLoader)) return
            hookedLoaders[classLoader] = true
        }
        if (Build.VERSION.SDK_INT >= 37) {
            runCatching { hookOriginOs7Gate(classLoader) }.onFailure(XposedBridge::log)
            runCatching { hookOriginOs7PolicyDispatch(classLoader) }.onFailure(XposedBridge::log)
            runCatching { hookOriginOs7ExpansionDiagnostics(classLoader) }.onFailure(XposedBridge::log)
        } else {
            hookAppReminders(classLoader)
            deoptimizeKnownCallers(classLoader)
            runCatching { hookExpandedContentRefresh(classLoader) }.onFailure(XposedBridge::log)
            runCatching { hookIslandUpdateOperation(classLoader) }.onFailure(XposedBridge::log)
            runCatching { hookLiveUpdateDispatch(classLoader) }.onFailure(XposedBridge::log)
        }
        runCatching { hookFlashlightContent(classLoader) }.onFailure(XposedBridge::log)
        runCatching { hookLeftText(classLoader) }.onFailure(XposedBridge::log)
        registerFlashlightIsland(classLoader)
        runCatching { registerBluetoothIsland(classLoader) }.onFailure(XposedBridge::log)
        runCatching { registerSystemNotices(classLoader) }.onFailure(XposedBridge::log)
        if (currentApplication() == null) {
            Handler(Looper.getMainLooper()).postDelayed({
                runCatching { registerFlashlightIsland(classLoader) }.onFailure(XposedBridge::log)
                runCatching { registerBluetoothIsland(classLoader) }.onFailure(XposedBridge::log)
                runCatching { registerSystemNotices(classLoader) }.onFailure(XposedBridge::log)
            }, 1500)
        }
    }

    private fun hookOriginOs7Gate(classLoader: ClassLoader) {
        val type = HookDiagnostics.findClass("com.vivo.notification.template.v2.SuperXUtils", false, classLoader)
        val method = type.diagnosticMethod("shouldLiveUpdateConvertToIsland", StatusBarNotification::class.java)
        XposedBridge.hookMethod(method, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val sbn = param.args.firstOrNull() as? StatusBarNotification ?: return
                val ownFlashlight = flashlightEnabled() && sbn.tag == "zeroxware_flashlight"
                val ownBluetooth = bluetoothEnabled() && sbn.tag == BLUETOOTH_TAG || noticeCard(sbn.tag)
                if (ownFlashlight || ownBluetooth || (enabled() && isLiveUpdate(sbn.notification)) ||
                    (progressAllowed(sbn) && isProgressNotification(sbn.notification) && !isFinishedProgress(sbn.notification) &&
                        sbn.notification.extras.getString(Notification.EXTRA_TEMPLATE)?.endsWith("\$ProgressStyle") == true)) {
                    param.result = true
                }
            }
        })
        // The CN firmware has a SECOND whitelist in the card renderer. Opening
        // only the policy gate creates a capsule whose expanded card is empty.
        // Its native CustomSuperXTemplate recovers the notification Builder and
        // renders ProgressStyle/MetricStyle through createBigContentView().
        val templates = HookDiagnostics.findClass("com.vivo.notification.template.v2.SuperXTemplateUtils", false, classLoader)
        // These verified callers may contain the AOT-inlined whitelist check.
        deoptimize(templates.diagnosticMethod("getTemplateLayoutId", StatusBarNotification::class.java, Int::class.javaPrimitiveType))
        val custom = HookDiagnostics.findClass("com.vivo.notification.template.v2.template.CustomSuperXTemplate", false, classLoader)
        deoptimize(custom.diagnosticMethod("applyContent", StatusBarNotification::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType))
        XposedBridge.hookMethod(templates.diagnosticMethod("isLiveNotification", StatusBarNotification::class.java), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val sbn = param.args[0] as? StatusBarNotification ?: return
                if (originOs7NativeCard(sbn)) param.result = true
            }
        })
        XposedBridge.hookMethod(templates.diagnosticMethod("getTemplateLayoutId", StatusBarNotification::class.java, Int::class.javaPrimitiveType), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val sbn = param.args[0] as? StatusBarNotification ?: return
                if (param.args[1] != 2 || !originOs7NativeCard(sbn)) return
                if ((param.result as? Int ?: -1) <= 0)
                    HookDiagnostics.event("OriginIslandLiveUpdatesHook", "NOT_APPLIED", "native expanded template unavailable")
                else HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "native expanded template resolved")
            }
        })
    }

    private fun originOs7NativeCard(sbn: StatusBarNotification): Boolean {
        val notification = sbn.notification
        val template = notification.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        val supported = template.isEmpty() || template.endsWith("\$ProgressStyle") || template.endsWith("\$MetricStyle")
        if (!supported) return false
        return (flashlightEnabled() && sbn.tag == "zeroxware_flashlight") ||
            (bluetoothEnabled() && sbn.tag == BLUETOOTH_TAG) || noticeCard(sbn.tag) ||
            (allProgressEnabled() && notification.extras.getBoolean(CONVERTED_PROGRESS, false)) ||
            (enabled() && isLiveUpdate(notification))
    }

    private fun hookOriginOs7PolicyDispatch(loader: ClassLoader) {
        val policy = originOs7Policy(loader)
        val listener = policy.javaClass.getDeclaredField("mSuperXListener").get(policy)
        val listenerType = listener.javaClass
        synchronized(hookedDispatchClasses) {
            if (hookedDispatchClasses.containsKey(listenerType)) return
            hookedDispatchClasses[listenerType] = true
        }
        val arrived = listenerType.diagnosticMethod("onSuperXNotificationArrived", StatusBarNotification::class.java)
        XposedBridge.hookMethod(arrived, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val source = param.args[0] as? StatusBarNotification ?: return
                val notification = source.notification
                if (!progressAllowed(source) || !isProgressNotification(notification) || isFinishedProgress(notification) ||
                    notification.extras.getBoolean(CONVERTED_PROGRESS, false) || (enabled() && isLiveUpdate(notification))) return
                // Convert once inside this policy's listener. Other notification
                // listeners retain the original payload; no after-hook replay.
                param.args[0] = convertedProgressNotification(source, convertedProgressKeys.contains(source.key))
            }

            override fun afterSafe(param: MethodHookParam) {
                if (param.hasThrowable()) return
                val sbn = param.args[0] as? StatusBarNotification ?: return
                if (!originOs7NativeCard(sbn)) {
                    if (isFinishedProgress(sbn.notification)) convertedProgressKeys.remove(sbn.key)
                    return
                }
                val tracked = policy.javaClass.getDeclaredField("mCurrentShowChipsNotisInfo").get(policy) as? Map<*, *>
                val converted = sbn.notification.extras.getBoolean(CONVERTED_PROGRESS, false)
                if (tracked?.containsKey(sbn.key) == true) {
                    if (converted) convertedProgressKeys.add(sbn.key)
                    HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "OriginOS7 native policy accepted ${if (converted) "converted progress" else "live update"}")
                } else HookDiagnostics.event("OriginIslandLiveUpdatesHook", "NOT_APPLIED", "OriginOS7 native policy rejected notification")
            }
        })
        XposedBridge.hookMethod(listenerType.diagnosticMethod("onSuperXNotificationRemoved", StatusBarNotification::class.java, Int::class.javaPrimitiveType), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val sbn = param.args[0] as? StatusBarNotification ?: return
                convertedProgressKeys.remove(sbn.key)
            }
        })
    }

    private fun hookOriginOs7ExpansionDiagnostics(loader: ClassLoader) {
        val type = HookDiagnostics.findClass(DYNAMIC_CAPSULE_CLASS, false, loader)
        // updateDataDisplay(int,boolean) already invokes requestContentUpdate in
        // the captured APK. Observe the transition without scheduling a replay.
        XposedBridge.hookMethod(type.diagnosticMethod("updateDataDisplay", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (islandFeaturesEnabled() && param.args[0] == 4)
                    HookDiagnostics.event("OriginIslandLiveUpdatesHook", "EXPANSION_REQUESTED", "native state=4")
            }
        })
        val content = HookDiagnostics.findClass(CAPSULE_CONTENT_CLASS, false, loader)
        XposedBridge.hookMethod(content.diagnosticMethod("setContentView", View::class.java), object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (!islandFeaturesEnabled() || view.id == View.NO_ID ||
                    view.resources.getResourceEntryName(view.id) != "cap_expanded") return
                if (param.args[0] == null)
                    HookDiagnostics.event("OriginIslandLiveUpdatesHook", "NOT_APPLIED", "expanded content cleared")
                else HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "expanded content assigned")
            }
        })
    }

    private fun hookLockIslandVisibility() {
        if (!lockVisibilityHooked.compareAndSet(false, true)) return
        XposedBridge.hookAllMethods(View::class.java, "setVisibility", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (!lockIslandActive.get() || !isLockIslandContainer(view)) return
                if (param.args.firstOrNull() is Int) param.args[0] = View.VISIBLE
            }
        })
        XposedBridge.hookAllMethods(View::class.java, "setAlpha", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (!lockIslandActive.get() || !isLockIslandContainer(view)) return
                if (param.args.firstOrNull() is Float) param.args[0] = 1f
            }
        })
    }

    private fun isLockIslandContainer(view: View): Boolean {
        return view.javaClass.name in setOf(
            DYNAMIC_CAPSULE_CLASS,
            "com.vivo.systemuiplugin.superx.statusbar.CapsuleFrameLayout"
        )
    }

    private fun hookClassLoaderDiscovery() {
        if (!classLoaderHooked.compareAndSet(false, true)) return
        listOf(PLUGIN_LISTENER_CLASS, LIVE_POLICY_CLASS, DYNAMIC_CAPSULE_CLASS).forEach { name ->
            ClassWatcher.watch(name, null) { loaded ->
                loaded.classLoader?.let { loader -> runCatching { installForLoader(loader) }.onFailure(XposedBridge::log) }
            }
        }
    }

    private fun hookOverseasGate() {
        val type = HookDiagnostics.findClass("android.os.FtBuild", false, null)
        val method = type.diagnosticMethod("isOverSeas").apply { isAccessible = true }
        deoptimize(method)
        XposedBridge.hookAllMethods(type, "isOverSeas", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun beforeSafe(param: MethodHookParam) {
                if (islandFeaturesEnabled() && relevantCaller()) param.setResult(true)
            }
        })
    }

    private fun hookAppReminders(classLoader: ClassLoader) {
        runCatching {
            val type = HookDiagnostics.findClass(
                "com.vivo.systemui.statusbar.notification.settings.island.controllers.AppReminderPreferenceController",
                false,
                classLoader
            )
            type.diagnosticMethod("isAvailable").apply {
                isAccessible = true
                deoptimize(this)
            }
            XposedBridge.hookAllMethods(type, "isAvailable", object : DiagnosticHook(Int.MAX_VALUE) {
                override fun beforeSafe(param: MethodHookParam) {
                    if (islandFeaturesEnabled()) param.setResult(true)
                }
            })
        }.onFailure(XposedBridge::log)
        runCatching {
            val settingsType = HookDiagnostics.findClass(
                "com.vivo.systemui.statusbar.notification.settings.AtomIslandSettings",
                false,
                classLoader
            )
            val resourcesType = HookDiagnostics.findClass(
                "com.vivo.systemuiplugin.systemuisettings.R\$xml",
                false,
                classLoader
            )
            val resourceId = resourcesType.getDeclaredField("vivo_overseas_island_settings").apply { isAccessible = true }.getInt(null)
            settingsType.diagnosticMethod("getPreferenceScreenResId").apply {
                isAccessible = true
                deoptimize(this)
            }
            XposedBridge.hookAllMethods(settingsType, "getPreferenceScreenResId", object : DiagnosticHook(Int.MAX_VALUE) {
                override fun beforeSafe(param: MethodHookParam) {
                    if (islandFeaturesEnabled()) param.setResult(resourceId)
                }
            })
        }.onFailure(XposedBridge::log)
    }

    private fun hookExpandedContentRefresh(classLoader: ClassLoader) {
        val type = HookDiagnostics.findClass(DYNAMIC_CAPSULE_CLASS, false, classLoader)
        val updateMethod = type.diagnosticMethod("updateDataDisplay", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply {
            isAccessible = true
            deoptimize(this)
        }
        XposedBridge.hookAllMethods(type, updateMethod.name, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (!islandFeaturesEnabled() || param.args.firstOrNull() != 4) return
                val target = param.thisObject
                if (target !is View) return
                target.postDelayed({
                    runCatching {
                        type.diagnosticMethod("requestContentUpdate").apply { isAccessible = true }.invoke(target)
                    }
                }, 150L)
            }
        })
    }

    private fun hookLiveUpdateDispatch(classLoader: ClassLoader) {
        val listenerType = HookDiagnostics.findClass(PLUGIN_LISTENER_CLASS, false, classLoader)
        synchronized(hookedDispatchClasses) {
            if (hookedDispatchClasses.containsKey(listenerType)) return
            hookedDispatchClasses[listenerType] = true
        }
        XposedBridge.hookAllMethods(listenerType, "onNotificationPosted", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun afterSafe(param: MethodHookParam) {
                val sbn = param.args.filterIsInstance<StatusBarNotification>().firstOrNull() ?: return
                val notification = sbn.notification
                if (convertedProgressKeys.contains(sbn.key) &&
                    (!isProgressNotification(notification) || isFinishedProgress(notification))
                ) {
                    runCatching { removeFromNativeIsland(classLoader, sbn.key) }.onFailure(XposedBridge::log)
                    convertedProgressKeys.remove(sbn.key)
                    return
                }
                when {
                    enabled() && isLiveUpdate(notification) -> runCatching { sendToNativeIsland(classLoader, sbn, false) }.onFailure(XposedBridge::log)
                    progressAllowed(sbn) && isProgressNotification(notification) && !isFinishedProgress(notification) -> runCatching {
                        sendToNativeIsland(classLoader, sbn, true)
                    }.onFailure(XposedBridge::log)
                }
            }
        })
        XposedBridge.hookAllMethods(listenerType, "onNotificationRemoved", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val sbn = param.args.filterIsInstance<StatusBarNotification>().firstOrNull() ?: return
                if (!convertedProgressKeys.remove(sbn.key)) return
                runCatching { removeFromNativeIsland(classLoader, sbn.key) }.onFailure(XposedBridge::log)
            }
        })
    }

    /**
     * Text on the left of the collapsed island for the module's own cards. On CN firmware vivo's
     * ProgressStyleHandler draws only the small icon there (template 101); the icon-and-text
     * template 1 is reserved for overseas builds. Cards that carry [LEFT_TEXT] get that text after
     * the icon (template 1), or alone with [LEFT_NO_ICON] (template 2). [LEFT_ICON] replaces the
     * monochrome small icon there with a colour one, such as an app's icon.
     */
    private fun hookLeftText(classLoader: ClassLoader) {
        val handler = runCatching { HookDiagnostics.findClass(PROGRESS_HANDLER_CLASS, false, classLoader) }.getOrNull() ?: return
        synchronized(hookedLeftTextClasses) {
            if (hookedLeftTextClasses.containsKey(handler)) return
            hookedLeftTextClasses[handler] = true
        }
        XposedBridge.hookAllMethods(handler, "buildLeftIsland", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val sbn = param.args.firstOrNull() as? StatusBarNotification ?: return
                val extras = sbn.notification.extras
                val text = extras.getCharSequence(LEFT_TEXT)
                val ownIcon = extras.getParcelable(LEFT_ICON, Icon::class.java)
                if (text == null && ownIcon == null) return
                val bean = param.result ?: return
                val type = bean.javaClass
                // 1: icon and text; 2: text only (a null icon in 1 falls back to the app icon);
                // without text the icon-only 101 stays.
                val textOnly = extras.getBoolean(LEFT_NO_ICON)
                if (text != null) type.getMethod("setLeftTemplate", Int::class.javaPrimitiveType).invoke(bean, if (textOnly) 2 else 1)
                if (!textOnly) type.getMethod("setLeftIcon", Icon::class.java).invoke(bean, ownIcon ?: sbn.notification.smallIcon)
                if (text != null) type.getMethod("setLeftContent", CharSequence::class.java).invoke(bean, text)
                HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "left text ${sbn.tag}")
            }
        })
    }

    private fun hookFlashlightContent(classLoader: ClassLoader) {
        val contentType = HookDiagnostics.findClass(CAPSULE_CONTENT_CLASS, false, classLoader)
        synchronized(hookedFlashlightContentClasses) {
            if (hookedFlashlightContentClasses.containsKey(contentType)) return
            hookedFlashlightContentClasses[contentType] = true
        }
        XposedBridge.hookAllMethods(contentType, "setContentView", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun beforeSafe(param: MethodHookParam) {
                if (!flashlightEnabled()) return
                val host = param.thisObject as? View ?: return
                val incoming = param.args.firstOrNull() as? View ?: return
                if (incoming is FlashlightIslandControlView) return
                val entryName = runCatching { host.resources.getResourceEntryName(host.id) }.getOrNull() ?: return
                if (entryName != "cap_expanded") return
                if (!containsFlashlightMarker(incoming)) {
                    fitCard(host, false)
                    return
                }
                param.args[0] = FlashlightIslandControlView(host.context)
                fitCard(host, true)
                HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "flashlight expanded control assigned")
            }
        })
    }

    /**
     * The expanded card is as wide as `cap_expanded`, centred on the cutout (ContainerAnimatorCommon
     * reads its width), and vivo lays that out across the screen. The flashlight card is narrower,
     * like the iPhone's, so the container wraps it; other cards get the full width back.
     */
    private fun fitCard(host: View, flashlight: Boolean) {
        val params = host.layoutParams ?: return
        val width = if (flashlight) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
        if (params.width == width) return
        params.width = width
        host.layoutParams = params
    }

    private fun containsFlashlightMarker(view: View): Boolean {
        if (view.contentDescription?.toString()?.contains(FLASHLIGHT_TITLE, true) == true) return true
        if (view is TextView && view.text?.toString()?.contains(FLASHLIGHT_TITLE, true) == true) return true
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                if (containsFlashlightMarker(view.getChildAt(index))) return true
            }
        }
        return false
    }

    private fun registerFlashlightIsland(classLoader: ClassLoader) {
        runCatching { HookDiagnostics.findClass(LIVE_POLICY_CLASS, false, classLoader) }.getOrNull() ?: return
        synchronized(flashlightCallbacks) {
            if (flashlightCallbacks.containsKey(classLoader)) return
        }
        val application = currentApplication() ?: return
        val manager = application.getSystemService(Application.CAMERA_SERVICE) as CameraManager
        val cameraId = FlashlightIslandControlView.flashCameraId(application) ?: return
        if (flashlightOffReceiverRegistered.compareAndSet(false, true)) {
            application.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (intent.action == ACTION_FLASHLIGHT_OFF) runCatching { manager.setTorchMode(cameraId, false) }
                            .onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "flashlight off", it) }
                    }
                },
                IntentFilter(ACTION_FLASHLIGHT_OFF).apply { addAction(ACTION_FLASHLIGHT_SHOW) },
                Context.RECEIVER_NOT_EXPORTED
            )
        }
        val handler = Handler(Looper.getMainLooper())
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(id: String, enabled: Boolean) {
                if (id != cameraId) return
                handler.post {
                    runCatching {
                        val notification = flashlightNotification()
                        if (enabled && flashlightEnabled()) {
                            sendToNativeIsland(classLoader, notification, true)
                        } else {
                            removeFromNativeIsland(classLoader, notification.key)
                            convertedProgressKeys.remove(notification.key)
                        }
                    }.onFailure(XposedBridge::log)
                }
            }
        }
        synchronized(flashlightCallbacks) { flashlightCallbacks[classLoader] = callback }
        runCatching { manager.registerTorchCallback(callback, handler) }.onFailure(XposedBridge::log)
    }

    /**
     * A card like the iPhone's AirPods pop-up: when any Bluetooth device connects, the island
     * shows its name and battery for a few seconds. Battery levels arriving while the card is up
     * (headsets report theirs a moment after connecting) update it; a disconnect takes it down.
     */
    private fun registerBluetoothIsland(classLoader: ClassLoader) {
        // The policy lives in SystemUI; the island's own process must not post a second card.
        if (Application.getProcessName() != "com.android.systemui") return
        runCatching { HookDiagnostics.findClass(LIVE_POLICY_CLASS, false, classLoader) }.getOrNull() ?: return
        bluetoothLoader = classLoader
        val application = currentApplication() ?: return
        if (!bluetoothReceiverRegistered.compareAndSet(false, true)) return
        val handler = Handler(Looper.getMainLooper())
        val connectedAt = HashMap<String, Long>()
        var shown: String? = null
        val hide = Runnable {
            val address = shown ?: return@Runnable
            shown = null
            runCatching {
                val key = bluetoothNotification(address, -1).key
                removeFromNativeIsland(bluetoothLoader ?: return@runCatching, key)
                convertedProgressKeys.remove(key)
            }.onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "bluetooth hide", it) }
        }
        fun show(device: BluetoothDevice, level: Int) {
            val loader = bluetoothLoader ?: return
            if (!bluetoothEnabled()) return
            val address = device.address ?: return
            val name = runCatching { device.alias ?: device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: address
            runCatching { BluetoothIsland.remember(application.contentResolver, BluetoothIsland.Device(address, name)) }
            if (address in BluetoothIsland.excluded(application.contentResolver)) return
            runCatching {
                if (shown != null && shown != address) hide.run()
                shown = address
                sendToNativeIsland(loader, bluetoothNotification(name, level), true)
                handler.removeCallbacks(hide)
                handler.postDelayed(hide, BLUETOOTH_CARD_MS)
                HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "bluetooth card level=$level")
            }.onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "bluetooth show", it) }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                val address = device.address ?: return
                HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK", "bluetooth ${intent.action?.substringAfterLast('.')}")
                when (intent.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        // A device that drops and comes back right after its card is not news.
                        val last = connectedAt[address]
                        if (last != null && android.os.SystemClock.uptimeMillis() - last < BLUETOOTH_REPEAT_MS) return
                        // The name and the first battery report settle shortly after the link.
                        handler.postDelayed({
                            connectedAt[address] = android.os.SystemClock.uptimeMillis()
                            show(device, batteryLevel(device))
                        }, BLUETOOTH_SETTLE_MS)
                    }
                    ACTION_BATTERY_LEVEL_CHANGED -> {
                        val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                        if (shown == address && level >= 0) show(device, level)
                    }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (shown == address) {
                        handler.removeCallbacks(hide)
                        hide.run()
                    }
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED).apply {
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(ACTION_BATTERY_LEVEL_CHANGED)
        }
        runCatching { application.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED) }
            .onSuccess { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "REGISTERED", "bluetooth island receiver") }
            .onFailure {
                bluetoothReceiverRegistered.set(false)
                HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "bluetooth receiver", it)
            }
    }

    /** BluetoothDevice.getBatteryLevel(): hidden, -1 while unknown. */
    /**
     * Screenshot and clipboard notices (see [SystemNotices]), in SystemUI only: the list of apps
     * that saw a screenshot comes from system_server, the clipboard from SystemUI's own listener.
     */
    private fun registerSystemNotices(classLoader: ClassLoader) {
        if (Application.getProcessName() != "com.android.systemui") return
        runCatching { HookDiagnostics.findClass(LIVE_POLICY_CLASS, false, classLoader) }.getOrNull() ?: return
        noticeLoader = classLoader
        val application = currentApplication() ?: return
        if (!noticesRegistered.compareAndSet(false, true)) return
        val handler = Handler(Looper.getMainLooper())
        val hides = HashMap<String, Runnable>()
        val stages = HashMap<String, Runnable>()
        fun card(tag: String, id: Int, icon: Int, title: String, text: String, short: String, left: String? = null,
                 leftIcon: Icon? = null, hideMs: Long = NOTICE_CARD_MS) {
            val loader = noticeLoader ?: return
            runCatching {
                val sbn = noticeNotification(tag, id, icon, title, text, short, left, leftIcon)
                hides.remove(tag)?.let(handler::removeCallbacks)
                sendToNativeIsland(loader, sbn, true)
                val hide = Runnable {
                    runCatching { removeFromNativeIsland(loader, sbn.key); convertedProgressKeys.remove(sbn.key) }
                    hides.remove(tag)
                }
                hides[tag] = hide
                handler.postDelayed(hide, hideMs)
                HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "$tag card")
            }.onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "$tag card", it) }
        }
        val screenshots = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val apps = intent.getStringArrayExtra(SystemNotices.EXTRA_PACKAGES)?.toList().orEmpty()
                if (apps.isEmpty()) return
                val names = apps.map { SystemNotices.appLabel(application, it) }
                val who = names.joinToString(", ")
                val text = if (names.size == 1) "$who обнаружило создание скриншота" else "$who обнаружили создание скриншота"
                when (SystemNotices.mode(application.contentResolver, SystemNotices.SETTING_SCREENSHOT)) {
                    SystemNotices.ISLAND -> {
                        // Two beats, like the iPhone: "Скриншот · обнаружен" around the camera,
                        // then the (first) app's icon and who saw it.
                        stages.remove(SCREENSHOT_TAG)?.let(handler::removeCallbacks)
                        val appIcon = appIcon(application, apps[0])
                        card(SCREENSHOT_TAG, SCREENSHOT_NOTIFICATION_ID, R.drawable.ic_screenshot_island, "Скриншот обнаружен", text,
                            "обнаружен", left = "Скриншот", hideMs = SCREENSHOT_STAGE_MS + NOTICE_CARD_MS)
                        val who = Runnable {
                            stages.remove(SCREENSHOT_TAG)
                            card(SCREENSHOT_TAG, SCREENSHOT_NOTIFICATION_ID, R.drawable.ic_screenshot_island, "Скриншот обнаружен", text,
                                if (names.size == 1) names[0] else "${names.size} прил.", leftIcon = appIcon)
                        }
                        stages[SCREENSHOT_TAG] = who
                        handler.postDelayed(who, SCREENSHOT_STAGE_MS)
                    }
                    SystemNotices.AOSP -> postPlainNotice(application, SCREENSHOT_NOTIFICATION_ID, R.drawable.ic_screenshot_island, "Скриншот обнаружен", text)
                }
            }
        }
        runCatching {
            application.registerReceiver(screenshots, IntentFilter(SystemNotices.ACTION_SCREENSHOT_DETECTED),
                SystemNotices.SENDER_PERMISSION, handler, Context.RECEIVER_EXPORTED)
        }.onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "screenshot receiver", it) }
        val clipboard = application.getSystemService(android.content.ClipboardManager::class.java) ?: return
        clipboard.addPrimaryClipChangedListener {
            val mode = SystemNotices.mode(application.contentResolver, SystemNotices.SETTING_CLIPBOARD)
            if (mode == SystemNotices.OFF) return@addPrimaryClipChangedListener
            if (mode == SystemNotices.AOSP) {
                if (!SystemNotices.showAospClipboard()) HookDiagnostics.event("OriginIslandLiveUpdatesHook", "NOT_FOUND", "AOSP clipboard listener")
                return@addPrimaryClipChangedListener
            }
            val clip = runCatching { clipboard.primaryClip }
                .onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "clipboard read", it) }
                .getOrNull()
            val source = SystemNotices.clipSource(clipboard)
            // A locked device keeps the clip to itself (null): the card then just says "copied".
            val preview = clip?.let { SystemNotices.preview(application, it) } ?: "Скопировано в буфер обмена"
            val title = source?.let { "Скопировано из «${SystemNotices.appLabel(application, it)}»" } ?: "Скопировано"
            card(CLIPBOARD_TAG, CLIPBOARD_NOTIFICATION_ID, R.drawable.ic_clipboard_island, title, preview, "Скопировано")
        }
        HookDiagnostics.event("OriginIslandLiveUpdatesHook", "REGISTERED", "screenshot and clipboard notices")
    }

    /** A short-lived island card: the rune on the left, [short] on the right, [title] and [text] expanded. */
    private fun noticeNotification(tag: String, id: Int, iconRes: Int, title: String, text: String, short: String,
                                   left: String? = null, leftIcon: Icon? = null): StatusBarNotification {
        val application = currentApplication() ?: error("Application is unavailable")
        val packageName = "com.android.systemui"
        val packageInfo = application.packageManager.getApplicationInfo(packageName, 0)
        val icon = Icon.createWithResource(BuildConfig.APPLICATION_ID, iconRes)
        val style = Notification.ProgressStyle()
            .addProgressSegment(Notification.ProgressStyle.Segment(100))
            .setProgress(100)
        val notification = Notification.Builder(application, tag)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setStyle(style)
            .setShowWhen(false)
            .setShortCriticalText(short)
            .build()
        notification.extras.putString(Notification.EXTRA_TEMPLATE, "android.app.Notification\$ProgressStyle")
        notification.extras.putInt("progress_style_business_type", 1)
        notification.extras.putString("island.superx.landingInfo", packageName)
        notification.extras.putParcelable("island.superx.leftInfo.icon", icon)
        if (left != null) notification.extras.putCharSequence(LEFT_TEXT, left)
        if (leftIcon != null) notification.extras.putParcelable(LEFT_ICON, leftIcon)
        else if (left != null) notification.extras.putBoolean(LEFT_NO_ICON, true)
        return StatusBarNotification(
            packageName, packageName, id, tag, packageInfo.uid, 0, 0, notification,
            android.os.UserHandle.getUserHandleForUid(packageInfo.uid), System.currentTimeMillis()
        )
    }

    /** [pkg]'s launcher icon as a bitmap, sized for the island. */
    private fun appIcon(context: Context, pkg: String): Icon? = runCatching {
        val drawable = context.packageManager.getApplicationIcon(pkg)
        val size = (context.resources.displayMetrics.density * APP_ICON_DP).toInt().coerceAtLeast(1)
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(android.graphics.Canvas(bitmap))
        Icon.createWithBitmap(bitmap)
    }.onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "app icon $pkg", it) }.getOrNull()

    /** The Android way: an ordinary heads-up notification from SystemUI. */
    private fun postPlainNotice(context: Context, id: Int, iconRes: Int, title: String, text: String) {
        runCatching {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            if (manager.getNotificationChannel(NOTICE_CHANNEL) == null) {
                manager.createNotificationChannel(android.app.NotificationChannel(NOTICE_CHANNEL, "ZeroXWare", android.app.NotificationManager.IMPORTANCE_HIGH))
            }
            val notification = Notification.Builder(context, NOTICE_CHANNEL)
                .setSmallIcon(Icon.createWithResource(BuildConfig.APPLICATION_ID, iconRes))
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setTimeoutAfter(NOTICE_PLAIN_MS)
                .build()
            manager.notify(SCREENSHOT_TAG, id, notification)
        }.onFailure { HookDiagnostics.event("OriginIslandLiveUpdatesHook", "CALLBACK_ERROR", "plain notice", it) }
    }

    private fun batteryLevel(device: BluetoothDevice): Int = runCatching {
        device.javaClass.getMethod("getBatteryLevel").invoke(device) as Int
    }.getOrDefault(-1)

    /** "Galaxy Watch7 (78GN)" -> "Galaxy Watch7": the pairing code does not fit the island. */
    private fun shortDeviceName(name: String) = name.replace(Regex("""\s*\([0-9A-Z]{4}\)$"""), "").ifEmpty { name }

    private fun bluetoothNotification(name: String, level: Int): StatusBarNotification {
        val application = currentApplication() ?: error("Application is unavailable")
        val packageName = "com.android.systemui"
        val packageInfo = application.packageManager.getApplicationInfo(packageName, 0)
        val icon = Icon.createWithResource(BuildConfig.APPLICATION_ID, R.drawable.ic_bluetooth_island)
        val known = level in 0..100
        val text = if (known) "Подключено · $level %" else "Подключено"
        // Tapping the island opens Bluetooth settings; a content intent also lets the card expand.
        val open = PendingIntent.getActivity(application, BLUETOOTH_NOTIFICATION_ID,
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val style = Notification.ProgressStyle()
            .addProgressSegment(Notification.ProgressStyle.Segment(100))
            .setProgress(if (known) level else 100)
            .setStyledByProgress(true)
        val notification = Notification.Builder(application, BLUETOOTH_TAG)
            .setSmallIcon(icon)
            .setContentIntent(open)
            .setContentTitle(shortDeviceName(name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setStyle(style)
            .setShowWhen(false)
            .setShortCriticalText(shortDeviceName(name))
            .build()
        notification.extras.putString(Notification.EXTRA_TEMPLATE, "android.app.Notification\$ProgressStyle")
        notification.extras.putInt("progress_style_business_type", 1)
        notification.extras.putString("island.superx.landingInfo", packageName)
        notification.extras.putParcelable("island.superx.leftInfo.icon", icon)
        // Collapsed island: the Bluetooth rune and the battery on the left ([hookLeftText]), the
        // device name on the right (the short critical text).
        if (known) notification.extras.putCharSequence(LEFT_TEXT, "$level %")
        return StatusBarNotification(
            packageName, packageName, BLUETOOTH_NOTIFICATION_ID, BLUETOOTH_TAG, packageInfo.uid, 0, 0, notification,
            android.os.UserHandle.getUserHandleForUid(packageInfo.uid), System.currentTimeMillis()
        )
    }

    private fun registerLockScreenIsland(classLoader: ClassLoader) {
        if (!lockScreenStateEnabled()) return
        runCatching { HookDiagnostics.findClass(LIVE_POLICY_CLASS, false, classLoader) }.getOrNull() ?: return
        synchronized(lockIslandPollers) {
            if (lockIslandPollers.containsKey(classLoader)) return
        }
        val application = currentApplication() ?: return
        val keyguard = application.getSystemService(KeyguardManager::class.java)
        val power = application.getSystemService(PowerManager::class.java)
        val handler = Handler(Looper.getMainLooper())
        var wasShowing = false
        var lastLocked: Boolean? = null
        var hideScheduled = false
        val hide = Runnable {
            hideScheduled = false
            if (keyguard.isKeyguardLocked) return@Runnable
            runCatching { removeFromNativeIsland(classLoader, lockScreenNotification(false).key) }
            convertedProgressKeys.remove(lockScreenNotification(false).key)
            lockIslandActive.set(false)
            wasShowing = false
            lastLocked = null
        }
        lateinit var poller: Runnable
        poller = Runnable {
            if (!lockScreenStateEnabled()) {
                handler.removeCallbacks(hide)
                runCatching { removeFromNativeIsland(classLoader, lockScreenNotification(false).key) }
                convertedProgressKeys.remove(lockScreenNotification(false).key)
                lockIslandActive.set(false)
                return@Runnable
            }
            if (!power.isInteractive) {
                handler.removeCallbacks(hide)
                hideScheduled = false
                if (lockIslandActive.get()) runCatching { removeFromNativeIsland(classLoader, lockScreenNotification(true).key) }
                convertedProgressKeys.remove(lockScreenNotification(true).key)
                lockIslandActive.set(false)
                wasShowing = false
                lastLocked = null
                // Asleep: SCREEN_ON starts the polling again.
                return@Runnable
            }
            val showing = keyguard.isKeyguardLocked
            val locked = keyguard.isDeviceLocked
            if (showing) {
                handler.removeCallbacks(hide)
                hideScheduled = false
                wasShowing = true
                if (!lockIslandActive.get() || lastLocked != locked) {
                    lockIslandActive.set(true)
                    runCatching { sendToNativeIsland(classLoader, lockScreenNotification(locked), true) }.onFailure(XposedBridge::log)
                    lastLocked = locked
                }
            } else if (wasShowing || lockIslandActive.get()) {
                if (!lockIslandActive.get() || lastLocked != false) {
                    lockIslandActive.set(true)
                    runCatching { sendToNativeIsland(classLoader, lockScreenNotification(false), true) }.onFailure(XposedBridge::log)
                    lastLocked = false
                }
                if (!hideScheduled) {
                    hideScheduled = true
                    handler.postDelayed(hide, LOCK_HOME_DELAY)
                }
            }
            // Polled only while the lock screen shows or its card is on the way out; unlocked and
            // idle it waits for SCREEN_ON / USER_PRESENT instead of asking the keyguard 7 times a second.
            if (showing || hideScheduled || lockIslandActive.get()) handler.postDelayed(poller, LOCK_POLL_INTERVAL)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_USER_PRESENT) {
                    handler.removeCallbacks(poller)
                    handler.post(poller)
                }
            }
        }
        application.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            Context.RECEIVER_NOT_EXPORTED
        )
        synchronized(lockIslandPollers) { lockIslandPollers[classLoader] = poller }
        handler.post(poller)
    }

    private fun hookLockScreenIslandBean(classLoader: ClassLoader) {
        val beanType = HookDiagnostics.findClass("com.vivo.island.data.AtomIslandsBean", false, classLoader)
        synchronized(hookedLockBeanClasses) {
            if (hookedLockBeanClasses.containsKey(beanType)) return
            hookedLockBeanClasses[beanType] = true
        }
        XposedBridge.hookAllMethods(beanType, "forceShowIsland", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun beforeSafe(param: MethodHookParam) {
                if (isLockScreenBean(param.thisObject)) param.setResult(true)
            }
        })
        XposedBridge.hookAllMethods(beanType, "forceShowCardInKeyguard", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun beforeSafe(param: MethodHookParam) {
                if (isLockScreenBean(param.thisObject)) param.setResult(true)
            }
        })
    }

    private fun isLockScreenBean(bean: Any): Boolean {
        if (!lockScreenStateEnabled() || !lockIslandActive.get()) return false
        val sbn = runCatching { bean.javaClass.getMethod("getSbn").invoke(bean) as? StatusBarNotification }.getOrNull()
        if (sbn != null) return sbn.id == LOCK_NOTIFICATION_ID && sbn.tag == "zeroxware_lock_state"
        val notificationId = runCatching { bean.javaClass.getMethod("getNotificationId").invoke(bean)?.toString() }.getOrNull()
        return notificationId?.contains("zeroxware_lock_state") == true
    }

    private fun lockScreenNotification(locked: Boolean): StatusBarNotification {
        val application = currentApplication() ?: error("Application is unavailable")
        val packageName = "com.android.systemui"
        val packageInfo = application.packageManager.getApplicationInfo(packageName, 0)
        val icon = Icon.createWithResource(BuildConfig.APPLICATION_ID, if (locked) R.drawable.island_lock else R.drawable.island_unlock)
        val style = Notification.ProgressStyle()
            .addProgressSegment(Notification.ProgressStyle.Segment(1))
            .setProgress(if (locked) 0 else 1)
            .setStyledByProgress(true)
        val notification = Notification.Builder(application, "zeroxware_lock_state")
            .setSmallIcon(icon)
            .setContentTitle("")
            .setContentText("")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setStyle(style)
            .build()
        notification.extras.putString(Notification.EXTRA_TEMPLATE, "android.app.Notification\$ProgressStyle")
        notification.extras.putInt("progress_style_business_type", 1)
        notification.extras.putBoolean("notification.superx.showNotify", false)
        notification.extras.putString("island.superx.landingInfo", packageName)
        notification.extras.putParcelable("island.superx.leftInfo.icon", icon)
        notification.extras.putCharSequence("island.superx.leftInfo.content", "")
        return StatusBarNotification(
            packageName,
            packageName,
            LOCK_NOTIFICATION_ID,
            "zeroxware_lock_state",
            packageInfo.uid,
            0,
            0,
            notification,
            android.os.UserHandle.getUserHandleForUid(packageInfo.uid),
            System.currentTimeMillis()
        )
    }

    private fun flashlightNotification(): StatusBarNotification {
        val application = currentApplication() ?: error("Application is unavailable")
        val packageName = "com.android.systemui"
        val packageInfo = application.packageManager.getApplicationInfo(packageName, 0)
        val maximum = FlashlightIslandControlView.maximumStrength(application).coerceAtLeast(1)
        val progress = Settings.Global.getInt(application.contentResolver, FlashlightIslandControlView.SETTING_STRENGTH, maximum)
            .coerceIn(1, maximum)
        val icon = Icon.createWithResource(BuildConfig.APPLICATION_ID, R.drawable.ic_flashlight_island)
        val offIntent = PendingIntent.getBroadcast(
            application,
            FLASHLIGHT_NOTIFICATION_ID,
            Intent(ACTION_FLASHLIGHT_OFF).setPackage(application.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Native ProgressStyleHandler selects expand (0) only with a contentIntent.
        // SystemUI has no launcher activity, so its absent-intent fallback selects 2.
        // This inert action enables the native card; the off control stays separate.
        val showIntent = PendingIntent.getBroadcast(application, FLASHLIGHT_NOTIFICATION_ID,
            Intent(ACTION_FLASHLIGHT_SHOW).setPackage(application.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val style = Notification.ProgressStyle()
            .addProgressSegment(Notification.ProgressStyle.Segment(maximum))
            .setProgress(progress)
            .setStyledByProgress(true)
        val notification = Notification.Builder(application, "zeroxware_flashlight")
            .setSmallIcon(icon)
            .setContentIntent(showIntent)
            .setContentTitle(FLASHLIGHT_TITLE)
            .setContentText(FLASHLIGHT_TITLE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setStyle(style)
            .build()
        notification.extras.putString(Notification.EXTRA_TEMPLATE, "android.app.Notification\$ProgressStyle")
        notification.extras.putInt("progress_style_business_type", 1)
        notification.extras.putString("island.superx.landingInfo", packageName)
        notification.extras.putParcelable("island.superx.leftInfo.icon", icon)
        notification.extras.putCharSequence("island.superx.leftInfo.content", FLASHLIGHT_TITLE)
        notification.extras.putCharSequence("island.superx.rightInfo.capsuleContent", "Выкл.")
        notification.extras.putInt("island.superx.rightInfo.capsuleBgColor", 0x33ffffff)
        notification.extras.putParcelable("island.superx.rightInfo.clickResp", offIntent)
        return StatusBarNotification(
            packageName,
            packageName,
            FLASHLIGHT_NOTIFICATION_ID,
            "zeroxware_flashlight",
            packageInfo.uid,
            0,
            0,
            notification,
            android.os.UserHandle.getUserHandleForUid(packageInfo.uid),
            System.currentTimeMillis()
        )
    }

    private fun removeFromNativeIsland(classLoader: ClassLoader, notificationKey: String) {
        val policyType = HookDiagnostics.findClass(LIVE_POLICY_CLASS, false, classLoader)
        if (Build.VERSION.SDK_INT >= 37) {
            val policy = originOs7Policy(classLoader)
            val tracked = policyType.getDeclaredField("mCurrentShowChipsNotisInfo").get(policy) as? MutableMap<*, *> ?: return
            val businessId = tracked.remove(notificationKey) as? String ?: return
            policyType.diagnosticMethod("sendIslandDelete", String::class.java).invoke(null, businessId)
            HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "OriginOS7 island removed")
            return
        }
        val policy = policyType.diagnosticMethod("getInstance").apply { isAccessible = true }.invoke(null)
        policyType.diagnosticMethod("deleteNotification", String::class.java)
            .apply { isAccessible = true }
            .invoke(policy, notificationKey)
    }

    private fun hookIslandUpdateOperation(classLoader: ClassLoader) {
        val proxyType = HookDiagnostics.findClass(ISLAND_SERVICE_PROXY_CLASS, false, classLoader)
        synchronized(hookedIslandProxyClasses) {
            if (hookedIslandProxyClasses.containsKey(proxyType)) return
            hookedIslandProxyClasses[proxyType] = true
        }
        XposedBridge.hookAllMethods(proxyType, "postIslandDataBean", object : DiagnosticHook(Int.MAX_VALUE) {
            override fun beforeSafe(param: MethodHookParam) {
                val bean = param.args.firstOrNull() ?: return
                if (isLockScreenBean(bean)) {
                    bean.javaClass.getMethod("setForceShowIsland", Boolean::class.javaPrimitiveType).invoke(bean, true)
                    bean.javaClass.getMethod("setForceShowCardInKeyguard", Boolean::class.javaPrimitiveType).invoke(bean, true)
                }
                val operation = convertedProgressOperation.get() ?: return
                bean.javaClass.methods.firstOrNull {
                    it.name == "setOperation" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
                }?.invoke(bean, operation)
            }
        })
    }

    private fun sendToNativeIsland(classLoader: ClassLoader, source: StatusBarNotification, convertProgress: Boolean) {
        if (Build.VERSION.SDK_INT >= 37) {
            val policy = originOs7Policy(classLoader)
            val sbn = if (convertProgress) convertedProgressNotification(source, convertedProgressKeys.contains(source.key)) else source
            val listener = policy.javaClass.getDeclaredField("mSuperXListener").get(policy)
            val contract = HookDiagnostics.findClass("com.vivo.systemuiplugin.systemui.statusbar.notification.PluginNotificationListenerImpl\$SuperXListener", false, classLoader)
            contract.diagnosticMethod("onSuperXNotificationArrived", StatusBarNotification::class.java).invoke(listener, sbn)
            val tracked = policy.javaClass.getDeclaredField("mCurrentShowChipsNotisInfo").get(policy) as? Map<*, *>
            if (tracked?.containsKey(sbn.key) == true) {
                if (convertProgress) convertedProgressKeys.add(source.key)
                HookDiagnostics.applied("OriginIslandLiveUpdatesHook", "OriginOS7 native policy accepted notification")
            } else HookDiagnostics.event("OriginIslandLiveUpdatesHook", "NOT_APPLIED", "OriginOS7 native policy rejected notification")
            return
        }
        val policyType = HookDiagnostics.findClass(LIVE_POLICY_CLASS, false, classLoader)
        val policy = policyType.diagnosticMethod("getInstance").apply { isAccessible = true }.invoke(null)
        val tracked = policyType.getDeclaredField("mCurrentShowChipsNotisInfo").apply { isAccessible = true }
            .get(policy) as? Map<*, *>
        if (!convertProgress && tracked?.containsKey(source.key) == true) {
            if (allProgressEnabled() && isProgressNotification(source.notification)) convertedProgressKeys.add(source.key)
            return
        }
        val isConvertedUpdate = convertProgress && convertedProgressKeys.contains(source.key)
        val sbn = if (convertProgress) convertedProgressNotification(source, isConvertedUpdate) else source
        val template = sbn.notification.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        if (convertProgress) convertedProgressOperation.set(if (isConvertedUpdate) 1 else 0)
        try {
            if (template.endsWith("\$ProgressStyle")) {
                policyType.diagnosticMethod("handleProgressStyleNotification", StatusBarNotification::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                    .invoke(policy, sbn, false)
            } else {
                policyType.diagnosticMethod("handleOnGoingNotification", StatusBarNotification::class.java)
                    .apply { isAccessible = true }
                    .invoke(policy, sbn)
            }
        } finally {
            if (convertProgress) convertedProgressOperation.remove()
        }
        if (convertProgress || allProgressEnabled() && isProgressNotification(source.notification)) convertedProgressKeys.add(source.key)
    }

    private fun originOs7Policy(loader: ClassLoader): Any =
        HookDiagnostics.findClass("$LIVE_POLICY_CLASS\$INNER", true, loader).getDeclaredField("INSTANCE").get(null)

    private fun convertedProgressNotification(source: StatusBarNotification, update: Boolean): StatusBarNotification {
        val application = currentApplication() ?: error("Application is unavailable")
        val original = source.notification
        val extras = original.extras
        val maximum = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 100).coerceAtLeast(1)
        val progress = extras.getInt(Notification.EXTRA_PROGRESS, 0).coerceIn(0, maximum)
        val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        val style = Notification.ProgressStyle()
            .addProgressSegment(Notification.ProgressStyle.Segment(maximum))
            .setProgress(progress)
            .setProgressIndeterminate(indeterminate)
            .setStyledByProgress(true)
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
            ?: runCatching {
                val info = application.packageManager.getApplicationInfo(source.packageName, 0)
                application.packageManager.getApplicationLabel(info)
            }.getOrNull()
            ?: source.packageName
        val content = extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
            ?: if (indeterminate) "In progress" else "$progress / $maximum"
        val icon = original.smallIcon ?: runCatching {
            val info = application.packageManager.getApplicationInfo(source.packageName, 0)
            Icon.createWithResource(source.packageName, info.icon)
        }.getOrNull()
        val builder = Notification.Builder(application, original.channelId.orEmpty())
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(original.contentIntent)
            .setDeleteIntent(original.deleteIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(original.`when`)
            .setShowWhen(original.`when` > 0L)
            .setColor(original.color)
            .setStyle(style)
        if (icon != null) builder.setSmallIcon(icon)
        val converted = builder.build()
        converted.extras.putAll(original.extras)
        converted.extras.putString(Notification.EXTRA_TEMPLATE, "android.app.Notification\$ProgressStyle")
        converted.extras.putBoolean(CONVERTED_PROGRESS, true)
        converted.extras.putInt("notification.superx.operation", if (update) 1 else 0)
        converted.extras.putBoolean("notification.superx.showNotify", false)
        converted.extras.putInt("notification.superx.template", 1)
        converted.extras.putParcelable("notification.superx.clickResp", original.contentIntent)
        converted.extras.putString("notification.superx.scene", "PROGRESS")
        converted.extras.putBundle("notification.superx.baseInfos", Bundle().apply {
            putParcelable("notification.superx.baseInfos.icon", icon)
            putCharSequence("notification.superx.baseInfos.title", title)
            putCharSequence("notification.superx.baseInfos.content", content)
        })
        return StatusBarNotification(
            source.packageName,
            source.opPkg,
            source.id,
            source.tag,
            source.uid,
            0,
            0,
            converted,
            source.user,
            source.postTime
        )
    }

    private fun hookAlwaysExpanded(classLoader: ClassLoader) {
        val rowType = runCatching {
            HookDiagnostics.findClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow", false, classLoader)
        }.getOrNull() ?: return
        synchronized(hookedRowClasses) {
            if (hookedRowClasses.containsKey(rowType)) return
            hookedRowClasses[rowType] = true
        }
        listOf("setUserExpanded", "setSystemExpanded", "setExpandable").forEach { methodName ->
            XposedBridge.hookAllMethods(rowType, methodName, object : DiagnosticHook(Int.MAX_VALUE) {
                override fun beforeSafe(param: MethodHookParam) {
                    if (!enabled() || !isLiveUpdateRow(param.thisObject)) return
                    if (param.args.isNotEmpty() && param.args[0] is Boolean) param.args[0] = true
                }
            })
        }
        listOf("onNotificationUpdated", "updateNotification", "resetUserExpansion").forEach { methodName ->
            XposedBridge.hookAllMethods(rowType, methodName, object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    if (enabled() && isLiveUpdateRow(param.thisObject)) forceExpanded(param.thisObject)
                }
            })
        }
    }

    private fun isLiveUpdateRow(row: Any): Boolean {
        val sbn = runCatching {
            row.javaClass.getMethod("getStatusBarNotification").invoke(row) as? StatusBarNotification
        }.getOrNull() ?: return false
        return isLiveUpdate(sbn.notification)
    }

    private fun forceExpanded(row: Any) {
        row.javaClass.methods.firstOrNull {
            it.name == "setSystemExpanded" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }?.invoke(row, true)
        row.javaClass.methods.firstOrNull {
            it.name == "setUserExpanded" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }?.invoke(row, true)
        (row as? View)?.requestLayout()
    }

    private fun isLiveUpdate(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        if (notification.flags and Notification.FLAG_PROMOTED_ONGOING != 0) return true
        return notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false) &&
            notification.flags and Notification.FLAG_ONGOING_EVENT != 0
    }

    private fun deoptimizeKnownCallers(classLoader: ClassLoader) {
        val classes = listOf(
            "com.vivo.systemuiplugin.superx.notification.ongoing.SuperXOnGoingNotificationPolicy\$1",
            "com.vivo.systemuiplugin.superx.notification.ongoing.SuperXOnGoingNotificationPolicy",
            "com.vivo.systemuiplugin.superx.statusbar.CapsuleFrameLayout",
            "com.vivo.island.SuperXNotificationDataController",
            "com.vivo.island.template.AtomMainIslandLeftTemplate",
            "com.vivo.island.template.AtomSideIslandTemplate",
            "com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl",
            "com.android.systemui.statusbar.notification.collection.coordinator.HeadsUpCoordinator"
        )
        classes.forEach { name ->
            runCatching {
                HookDiagnostics.findClass(name, false, classLoader).declaredMethods
                    .filter { relevantMethod(name, it) }
                    .forEach {
                        it.isAccessible = true
                        deoptimize(it)
                    }
            }.onFailure(XposedBridge::log)
        }
    }

    private fun relevantMethod(className: String, method: Method): Boolean {
        val name = method.name
        return when {
            className.endsWith("SuperXOnGoingNotificationPolicy\$1") -> name == "onSuperXNotificationArrived" || name == "onSuperXNotificationRemoved"
            className.endsWith("SuperXOnGoingNotificationPolicy") -> name == "handlePackageDied" || name == "onHeadsUpNotificationArrived" || name == "isOverseasTravel"
            className.endsWith("CapsuleFrameLayout") -> name.contains("lambda\$new")
            className.endsWith("SuperXNotificationDataController") -> name == "notifyArrived"
            className.endsWith("AtomMainIslandLeftTemplate") || className.endsWith("AtomSideIslandTemplate") -> name.contains("update") || name.contains("lambda\$")
            className.endsWith("HeadsUpManagerImpl") -> name == "showNotification"
            className.endsWith("HeadsUpCoordinator") -> true
            else -> false
        }
    }

    private fun deoptimize(method: Method) {
        runCatching {
            de.robv.android.xposed.XposedBridge::class.java.diagnosticMethod("deoptimizeMethod", java.lang.reflect.Member::class.java)
                .invoke(null, method)
        }.onFailure(XposedBridge::log)
    }

    private fun relevantCaller(): Boolean {
        return Thread.currentThread().stackTrace.any { element ->
            val name = element.className
            name.startsWith("com.vivo.island.") ||
                name.startsWith("com.vivo.systemui.statusbar.notification.settings.island.") ||
                name == LIVE_POLICY_CLASS && element.methodName == "isOverseasTravel"
        }
    }

    private fun enabled(): Boolean {
        val application = currentApplication() ?: return false
        return Settings.Global.getInt(application.contentResolver, SETTING_ENABLED, 0) == 1
    }

    private fun allProgressEnabled(): Boolean {
        val application = currentApplication() ?: return false
        return Settings.Global.getInt(application.contentResolver, SETTING_ALL_PROGRESS, 0) == 1
    }

    /** "Any progress" is on and the notification's app is not on its exclusion list. */
    private fun progressAllowed(sbn: StatusBarNotification): Boolean {
        if (!allProgressEnabled()) return false
        val application = currentApplication() ?: return false
        return sbn.packageName !in ProgressExclusions.read(application.contentResolver)
    }

    private fun flashlightEnabled(): Boolean {
        val application = currentApplication() ?: return false
        return Settings.Global.getInt(application.contentResolver, SETTING_FLASHLIGHT, 0) == 1
    }

    private fun bluetoothEnabled(): Boolean {
        val application = currentApplication() ?: return false
        return Settings.Global.getInt(application.contentResolver, BluetoothIsland.SETTING_ENABLED, 0) == 1
    }

    private fun lockScreenStateEnabled(): Boolean {
        val application = currentApplication() ?: return false
        return Settings.Global.getInt(application.contentResolver, SETTING_LOCK_SCREEN_STATE, 0) == 1
    }

    private fun islandFeaturesEnabled(): Boolean = enabled() || allProgressEnabled() || flashlightEnabled() || bluetoothEnabled() ||
        noticeCard(SCREENSHOT_TAG) || noticeCard(CLIPBOARD_TAG)

    /** Our screenshot / clipboard cards, while their notice is set to the island. */
    private fun noticeCard(tag: String?): Boolean {
        val key = when (tag) {
            SCREENSHOT_TAG -> SystemNotices.SETTING_SCREENSHOT
            CLIPBOARD_TAG -> SystemNotices.SETTING_CLIPBOARD
            else -> return false
        }
        val application = currentApplication() ?: return false
        return SystemNotices.mode(application.contentResolver, key) == SystemNotices.ISLAND
    }

    private fun currentApplication(): Application? {
        return runCatching {
            HookDiagnostics.findClass("android.app.ActivityThread").diagnosticMethod("currentApplication").invoke(null) as? Application
        }.getOrNull()
    }

    companion object {
        const val SETTING_ENABLED = "zeroxware_live_updates_origin_island"
        const val SETTING_ALL_PROGRESS = "zeroxware_all_progress_origin_island"
        const val SETTING_FLASHLIGHT = "zeroxware_flashlight_origin_island"
        const val SETTING_LOCK_SCREEN_STATE = "zeroxware_lock_screen_state_origin_island"
        private const val PLUGIN_LISTENER_CLASS = "com.vivo.systemuiplugin.systemui.statusbar.notification.PluginNotificationListenerImpl"
        private const val LIVE_POLICY_CLASS = "com.vivo.systemuiplugin.superx.notification.ongoing.SuperXOnGoingNotificationPolicy"
        private const val DYNAMIC_CAPSULE_CLASS = "com.vivo.island.view.DynamicCapsuleContainer"
        private const val ISLAND_SERVICE_PROXY_CLASS = "com.vivo.systemuiplugin.systemui.islands.IslandServiceProxy"
        private const val CAPSULE_CONTENT_CLASS = "com.vivo.island.view.CapsuleContentView"
        private const val CONVERTED_PROGRESS = "zrx.zeroxware.convertedProgress"
        private const val FLASHLIGHT_TITLE = "Фонарик"
        private const val FLASHLIGHT_NOTIFICATION_ID = 0x4f49
        private const val ACTION_FLASHLIGHT_OFF = "com.android.systemui.action.ZEROXWARE_FLASHLIGHT_OFF"
        private const val ACTION_FLASHLIGHT_SHOW = "com.android.systemui.action.ZEROXWARE_FLASHLIGHT_SHOW"
        private const val LOCK_NOTIFICATION_ID = 0x4f4c
        private const val BLUETOOTH_NOTIFICATION_ID = 0x4f42
        private const val BLUETOOTH_TAG = "zeroxware_bluetooth"
        private const val SCREENSHOT_TAG = "zeroxware_screenshot"
        private const val SCREENSHOT_STAGE_MS = 1_500L
        private const val PROGRESS_HANDLER_CLASS = "com.vivo.systemuiplugin.superx.notification.stylehandler.ProgressStyleHandler"
        /** Extras of the module's own cards: text for the left of the collapsed island. */
        private const val LEFT_TEXT = "zeroxware.island.leftText"
        private const val LEFT_NO_ICON = "zeroxware.island.leftNoIcon"
        private const val LEFT_ICON = "zeroxware.island.leftIcon"
        private const val APP_ICON_DP = 48f
        private const val CLIPBOARD_TAG = "zeroxware_clipboard"
        private const val SCREENSHOT_NOTIFICATION_ID = 0x4f53
        private const val CLIPBOARD_NOTIFICATION_ID = 0x4f43
        private const val NOTICE_CARD_MS = 4_000L
        private const val NOTICE_PLAIN_MS = 10_000L
        private const val NOTICE_CHANNEL = "zeroxware_notices"
        @Volatile private var noticeLoader: ClassLoader? = null
        private val noticesRegistered = AtomicBoolean(false)
        private const val BLUETOOTH_CARD_MS = 5_000L
        private const val BLUETOOTH_SETTLE_MS = 1_200L
        private const val BLUETOOTH_REPEAT_MS = 15_000L
        private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
        @Volatile private var bluetoothLoader: ClassLoader? = null
        private val bluetoothReceiverRegistered = AtomicBoolean(false)
        private const val LOCK_POLL_INTERVAL = 150L
        private const val LOCK_HOME_DELAY = 1000L
        private val overseasHooked = AtomicBoolean(false)
        private val classLoaderHooked = AtomicBoolean(false)
        private val hookedLoaders = Collections.synchronizedMap(WeakHashMap<ClassLoader, Boolean>())
        private val hookedDispatchClasses = Collections.synchronizedMap(WeakHashMap<Class<*>, Boolean>())
        private val hookedRowClasses = Collections.synchronizedMap(WeakHashMap<Class<*>, Boolean>())
        private val hookedIslandProxyClasses = Collections.synchronizedMap(WeakHashMap<Class<*>, Boolean>())
        private val hookedFlashlightContentClasses = Collections.synchronizedMap(WeakHashMap<Class<*>, Boolean>())
        private val hookedLeftTextClasses = Collections.synchronizedMap(WeakHashMap<Class<*>, Boolean>())
        private val hookedLockBeanClasses = Collections.synchronizedMap(WeakHashMap<Class<*>, Boolean>())
        private val flashlightCallbacks = Collections.synchronizedMap(WeakHashMap<ClassLoader, CameraManager.TorchCallback>())
        private val flashlightOffReceiverRegistered = AtomicBoolean(false)
        private val lockVisibilityHooked = AtomicBoolean(false)
        private val lockIslandActive = AtomicBoolean(false)
        private val lockIslandPollers = Collections.synchronizedMap(WeakHashMap<ClassLoader, Runnable>())
        private val convertedProgressKeys = Collections.synchronizedSet(mutableSetOf<String>())
        private val convertedProgressOperation = ThreadLocal<Int>()

        private fun isProgressNotification(notification: Notification): Boolean {
            if (notification.category == Notification.CATEGORY_TRANSPORT || notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return false
            if (notification.category == Notification.CATEGORY_MESSAGE ||
                notification.extras.containsKey(Notification.EXTRA_MESSAGES) ||
                notification.extras.containsKey(Notification.EXTRA_HISTORIC_MESSAGES)
            ) return false
            if (notification.actions.orEmpty().any { action ->
                    !action.remoteInputs.isNullOrEmpty() ||
                        action.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY ||
                        action.semanticAction == Notification.Action.SEMANTIC_ACTION_MARK_AS_READ
                }
            ) return false
            val template = notification.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
            if (template.endsWith("\$ProgressStyle")) return true
            val hasProgress = notification.extras.containsKey(Notification.EXTRA_PROGRESS)
            val maximum = notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val indeterminate = notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
            return hasProgress && (maximum > 0 || indeterminate)
        }

        private fun isFinishedProgress(notification: Notification): Boolean {
            if (notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)) return false
            val maximum = notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val progress = notification.extras.getInt(Notification.EXTRA_PROGRESS, 0)
            return maximum > 0 && progress >= maximum
        }
    }
}
