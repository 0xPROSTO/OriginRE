package zrx.zeroxware.icons

import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import zrx.zeroxware.app.Keys
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.glass.GlassIconMaterial
import zrx.zeroxware.glass.WidgetGlassHook
import zrx.zeroxware.launcher.LauncherNames

/** Final icon binding in the X300 APK, so both cached and freshly rasterized icons are handled. */
object OriginOs7IconHook {
    private val owned = Collections.synchronizedMap(WeakHashMap<Bitmap, Boolean>())
    private val cache = object : android.util.LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private var pack: LiveIconPack? = null

    fun component(model: Any): ComponentName? {
        val methods = model.javaClass.methods.filter {
            it.parameterCount == 0 && it.returnType == ComponentName::class.java && !Modifier.isStatic(it.modifiers)
        }
        // f.getComponentName() is a default returning null in this APK. M2() (N2() from launcher
        // 17.0.0.402) is the actual model contract; ItemIcon.getComponentName() reads the presenter.
        for (name in listOf("getComponentName", LauncherNames.componentGetter(model.javaClass.classLoader))) {
            methods.singleOrNull { it.name == name }?.invoke(model)?.let { return it as ComponentName }
        }
        return methods.singleOrNull()?.invoke(model) as? ComponentName
    }

    fun install(loader: ClassLoader) {
        val type = HookDiagnostics.findClass("com.bbk.launcher2.icon.ItemIcon", false, loader)
        val model = HookDiagnostics.findClass("com.bbk.launcher2.launcherCommon.mode.e", false, loader)
        // AppIcon -> ShortcutIcon -> ItemIcon. B7(Drawable,e) rasterizes then calls
        // l5(Bitmap,e), including cached icons. ComponentIcon is a sibling of AppIcon.
        // Hook the unique common bitmap binding rather than a sibling's override.
        // Runtime instrumentation may clear FINAL. Identify the interface contract
        // implemented by ItemIcon; I7 is a helper, absent from its interfaces.
        val contracts = type.interfaces.flatMap { it.methods.toList() }
        val methods = type.declaredMethods.filter {
            !it.isSynthetic && !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.size == 2 && it.parameterTypes[1] == model &&
                it.parameterTypes[0] == Bitmap::class.java &&
                contracts.any { contract -> contract.name == it.name && contract.parameterTypes.contentEquals(it.parameterTypes) && contract.returnType == it.returnType }
        }
        if (methods.size != 1) {
            HookDiagnostics.event("OriginOs7IconHook", "UNSUPPORTED_SIGNATURE", "expected 1 interface bitmap bind method, found ${methods.size}")
            return
        }
        methods.forEach { method ->
            HookBridge.hookMethod(method, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    // Spanning icons are themed where vivo binds the picture it reshaped (d8).
                    if (spans(view)) return
                    val target = param.args.getOrNull(1)?.let(::component) ?: component(view)
                    transform(view, target, param.args, "")
                }

                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (spans(view)) return
                    val bitmap = when (val bound = param.args.getOrNull(0)) { is Bitmap -> bound; is BitmapDrawable -> bound.bitmap; else -> null }
                    GlassIconMaterial.bind(view, bitmap)
                }
            })
        }
        installFolderPreview(loader)
        installSpanCache(type)
        runCatching { installShortcutBadge(loader) }.onFailure { HookDiagnostics.event("OriginOs7IconHook", "INSTALL_ERROR", "shortcut badge", it) }
        runCatching { installNotificationBadge(loader) }.onFailure { HookDiagnostics.event("OriginOs7IconHook", "INSTALL_ERROR", "notification badge", it) }
        runCatching { BootRefresh.install(loader) }.onFailure { HookDiagnostics.event("OriginOs7IconHook", "INSTALL_ERROR", "boot refresh", it) }
        runCatching { WidgetGlassHook.install(loader) }.onFailure { HookDiagnostics.event("WidgetGlassHook", "INSTALL_ERROR", "widgets", it) }
        GlassIconMaterial.install(loader)
    }

    /**
     * Icons spanning 1x2, 2x1 or 2x2 cells: vivo builds their picture in the span's shape from the
     * app's own icon in l5 (x3.b.t -> o, which ignores a themed bitmap) and binds it with
     * d8(Drawable, e); cached ones go through MorphItemIcon.setCompoundDrawablesFromCache to
     * ItemIcon's. Both get the glass on vivo's plate. 1x1 icons and folders keep their own binding.
     */
    private fun installSpanCache(type: Class<*>) {
        val bind = LauncherNames.spanBind(type.classLoader)
        val methods = listOfNotNull(
            runCatching { type.getDeclaredMethod("setCompoundDrawablesFromCache", Drawable::class.java) }.getOrNull(),
            type.declaredMethods.singleOrNull {
                it.name == bind && it.parameterCount == 2 && it.parameterTypes[0] == Drawable::class.java && it.returnType == Void.TYPE
            }
        )
        if (methods.size != 2) HookDiagnostics.event("OriginOs7IconHook", "UNSUPPORTED_SIGNATURE", "span icon binding: found ${methods.size} of 2")
        methods.forEach { method -> HookBridge.hookMethod(method, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (view.javaClass.name.contains("Folder") || !spans(view)) return
                transform(view, component(view), param.args, "span ")
            }

            override fun afterSafe(param: MethodHookParam) {
                val view = param.thisObject as? android.widget.TextView ?: return
                if (view.javaClass.name.contains("Folder") || !spans(view)) return
                val shown = (view.compoundDrawables.getOrNull(1) as? BitmapDrawable)?.bitmap
                // d8 redraws a spanning icon's picture (td.a.e) before showing it.
                val ours = (param.args.getOrNull(0) as? BitmapDrawable)?.bitmap
                if (shown != null && ours != null && shown !== ours) GlassIconMaterial.alias(shown, ours)
                GlassIconMaterial.bind(view, shown)
            }
        }) }
    }

    /**
     * [bitmap] in a drawable of the class vivo bound (its q0 keeps a RenderNode the launch
     * animation fades), sized like a cached one when [incoming] had bounds.
     */
    private fun sameKind(incoming: Drawable, view: View, bitmap: Bitmap): Drawable {
        val drawable = runCatching {
            incoming.javaClass.getConstructor(android.content.res.Resources::class.java, Bitmap::class.java).newInstance(view.resources, bitmap) as Drawable
        }.getOrElse { BitmapDrawable(view.resources, bitmap) }
        if (!incoming.bounds.isEmpty) drawable.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
        return drawable
    }

    /** Whether the item sits in the dock (Launcher3's hotseat container, -101). */
    private fun inDock(view: View): Boolean = runCatching {
        (view.javaClass.getMethod("getItemContainer").invoke(view) as? Number)?.toLong() == -101L
    }.getOrDefault(false)

    /** Whether the item covers more than one cell. */
    private fun spans(view: View): Boolean = runCatching {
        val info = view.javaClass.getMethod("getInfo").invoke(view) ?: return false
        val loader = view.javaClass.classLoader
        (info.javaClass.getMethod(LauncherNames.spanXGetter(loader)).invoke(info) as Int) > 1 ||
            (info.javaClass.getMethod(LauncherNames.spanYGetter(loader)).invoke(info) as Int) > 1
    }.getOrDefault(false)

    /**
     * Folder previews bypass the ItemIcon binding: ContainerForIconInFolder hands the cached
     * vivo bitmap straight to OriginFolderClickIcon.Oa(Bitmap,int,int,int,boolean) -> eb(...).
     * Both are hooked; the second sees an owned bitmap and keeps it.
     */
    private fun installFolderPreview(loader: ClassLoader) {
        val type = runCatching { HookDiagnostics.findClass("com.bbk.launcher2.folder.OriginFolderClickIcon", false, loader) }.getOrElse {
            HookDiagnostics.event("OriginOs7IconHook", "NOT_FOUND", "folder preview icon", it)
            return
        }
        val signature = arrayOf(Bitmap::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val methods = type.declaredMethods.filter {
            !it.isSynthetic && !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE && it.parameterTypes.contentEquals(signature)
        }
        if (methods.isEmpty()) {
            HookDiagnostics.event("OriginOs7IconHook", "UNSUPPORTED_SIGNATURE", "folder preview bitmap bind not found")
            return
        }
        methods.forEach { method ->
            HookBridge.hookMethod(method, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    transform(view, component(view), param.args, "folder ")
                }

                override fun afterSafe(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    GlassIconMaterial.bindFolderPreview(view, param.args.getOrNull(0) as? Bitmap)
                }
            })
        }
    }

    private fun transform(view: View, target: ComponentName?, args: Array<Any?>, label: String) {
        val options = IconOptions.of(view.context)
        val selectedPack = options[LiveIconPack.SETTING_PACK].orEmpty()
        val themed = options[Keys.THEMED_ICONS] == "1"
        val glass = options[ThemedIcons.SETTING_THEMED_GLASS] == "1"
        // Glass without themed icons, or with "keep icons", lays the glass over the app's own picture.
        val keep = selectedPack.isBlank() && glass && (!themed || options[Keys.GLASS_KEEP_ICONS] == "1")
        // OxygenOS's Flux icons stand in for themed and glass ones; an icon pack still wins.
        val flux = selectedPack.isBlank() && options[FluxIcons.SETTING] == "1"
        if (selectedPack.isBlank() && !themed && !keep && !flux) return
        if (target == null) {
            HookDiagnostics.event("OriginOs7IconHook", "NOT_APPLIED", "${label}binding has no component")
            return
        }
        val incoming = args[0]
        val original = when (incoming) { is Bitmap -> incoming; is BitmapDrawable -> incoming.bitmap; else -> return }
        if (original.isRecycled || owned.containsKey(original)) return
        val source = (incoming as? Drawable) ?: BitmapDrawable(view.resources, original)
        val night = view.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val dim = options[Keys.GLASS_DOCK_DIM] == "1" && inDock(view)
        // Under vivo's folder glass the plate is only marked (a tint over it darkened the icons).
        val mark = !dim && GlassIconMaterial.folderGlassUnder(view)
        // Flux colours follow the wallpaper's: its seed is part of the key.
        val seed = if (flux) FluxIcons.seed(view.context) else 0
        val key = "${System.identityHashCode(original)}:${original.generationId}:${target.flattenToString()}:$night:$keep:$dim:$mark:$seed:${options.hashCode()}"
        val result = cache.get(key) ?: run {
            ThemedIcons.dockDim.set(dim)
            ThemedIcons.markOnly.set(mark)
            try {
                val bitmap = when {
                    selectedPack.isNotBlank() -> (pack ?: LiveIconPack(view.context.applicationContext).also { pack = it })
                        .iconFor(target, original, source)
                    flux -> FluxIcons.render(view.context, original, target, SystemGlyphs.keyOf(target.packageName, target.className), FluxIcons.Look.of(options))
                    // "Keep icons" makes the glass from the picture vivo shows, not from the app's
                    // adaptive layers: icon -> glass instead of icon -> adaptive icon -> glass.
                    keep -> ThemedIcons.renderAospThemedLive(view.context, source, null, original.width, true, 1f, original, null, original.height)
                        ?: ThemedIcons.renderGlassKeep(view.context, original, target)
                    else -> {
                        val scale = (options[Keys.MONET_SCALE]?.toIntOrNull() ?: 100).coerceIn(ThemedIcons.SCALES_TYPED) / 100f
                        val glyphKey = SystemGlyphs.keyOf(target.packageName, target.className)
                        // Glass with the glyphs of Flux icons, flat or as iOS draws them; an icon without a plate keeps the themed glyph.
                        val style = FluxIcons.GlassStyle.of(options[ThemedIcons.SETTING_GLASS_GLYPH]?.toIntOrNull() ?: 0)
                        (if (glass && style != null) ThemedIcons.renderGlassFlux(view.context, original, target, glyphKey, scale, style) else null)
                            ?: ThemedIcons.renderAospThemedLive(view.context, source, glyphKey, original.width, true, scale, original, target, original.height)
                                ?.let { ThemedIconColors.withVivoTint(view.context, it) }
                    }
                } ?: return
                bitmap.density = original.density
                owned[bitmap] = true
                cache.put(key, bitmap)
                bitmap
            } finally {
                ThemedIcons.dockDim.remove()
                ThemedIcons.markOnly.remove()
            }
        }
        args[0] = if (incoming is Bitmap) result else sameKind(incoming as Drawable, view, result)
        HookDiagnostics.applied("OriginOs7IconHook", label + when {
            selectedPack.isNotBlank() -> "icon pack bitmap bound"
            flux -> "Flux bitmap bound"
            keep -> "glass over original bound"
            else -> "Material You bitmap bound"
        })
    }

    /**
     * Shortcut pictures are the shortcut's own icon with the app's icon as a badge, composed by
     * u1.g.a(shortcut, badge). The badge came straight from IconManager, so it kept the app's
     * original colours next to themed icons. With themed or glass icons it is themed the same way;
     * the app is known from the ShortcutIcon being rebuilt (w1).
     */
    private val badgeOwner = ThreadLocal<ComponentName?>()

    private fun installShortcutBadge(loader: ClassLoader) {
        val composer = HookDiagnostics.findClass(LauncherNames.pick(loader, "u1.g", "v1.g", "u1.g"), false, loader)
        val shortcut = HookDiagnostics.findClass("com.bbk.launcher2.icon.ShortcutIcon", false, loader)
        HookBridge.hookAllMethods(shortcut, LauncherNames.pick(loader, "w1", "A1", "A1"), object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val info = runCatching { param.thisObject.javaClass.getMethod("getInfo").invoke(param.thisObject) }.getOrNull()
                badgeOwner.set(info?.let(::component))
            }

            override fun afterSafe(param: MethodHookParam) = badgeOwner.remove()
        })
        composer.declaredMethods.filter { it.name == "a" && it.parameterTypes.contentEquals(arrayOf(Drawable::class.java, Drawable::class.java)) }.forEach { method ->
            HookBridge.hookMethod(method, object : DiagnosticHook() {
                override fun beforeSafe(param: MethodHookParam) {
                    val badge = param.args[1] as? Drawable ?: return
                    val owner = badgeOwner.get() ?: return
                    val context = HookDiagnostics.currentApplication() ?: return
                    val options = IconOptions.of(context)
                    val themed = options[Keys.THEMED_ICONS] == "1"
                    val glass = options[ThemedIcons.SETTING_THEMED_GLASS] == "1"
                    if ((!themed && !glass) || options[LiveIconPack.SETTING_PACK].orEmpty().isNotBlank() || options[FluxIcons.SETTING] == "1") return
                    val size = badge.intrinsicWidth.takeIf { it > 0 } ?: 144
                    val key = "badge:${owner.flattenToString()}:$size:${options.hashCode()}"
                    val bitmap = cache.get(key)
                        ?: ThemedIcons.renderBadge(context, badge, owner, size)
                            ?.let { if (glass) ThemedIcons.graphite(it) else it }
                            ?.also { cache.put(key, it) }
                        ?: return
                    param.args[1] = BitmapDrawable(context.resources, bitmap)
                    HookDiagnostics.applied("OriginOs7IconHook", "shortcut badge themed")
                }
            })
        }
    }

    /**
     * Notification dots: vivo's red badge stands out on glass icons. Every dot (icons, folders,
     * folder previews) is a bitmap from q1.k.a(count, ...), which q0 then draws as it is; with glass
     * on it comes back in graphite with white digits. A colour filter on the drawable did nothing.
     */
    private fun installNotificationBadge(loader: ClassLoader) {
        val util = HookDiagnostics.findClass(LauncherNames.pick(loader, "q1.k", "r1.k", "q1.k"), false, loader)
        val methods = util.declaredMethods.filter { it.name == "a" && it.returnType == Bitmap::class.java && it.parameterTypes.firstOrNull() == Long::class.javaPrimitiveType }
        if (methods.isEmpty()) {
            HookDiagnostics.event("OriginOs7IconHook", "UNSUPPORTED_SIGNATURE", "notification dot bitmap not found")
            return
        }
        methods.forEach { method ->
            HookBridge.hookMethod(method, object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val dot = param.result as? Bitmap ?: return
                    if (dot.isRecycled) return
                    val context = HookDiagnostics.currentApplication() ?: return
                    val options = IconOptions.of(context)
                    if (options[ThemedIcons.SETTING_THEMED_GLASS] != "1" || options[FluxIcons.SETTING] == "1") return
                    param.result = ThemedIcons.graphite(dot)
                    HookDiagnostics.applied("OriginOs7IconHook", "notification dot graphite")
                }
            })
        }
    }

    /**
     * The icon settings, read once and kept until one of them changes: binds come by the dozen
     * on every launcher start, and each would query ~13 settings otherwise.
     */
    internal object IconOptions {
        private val keys = listOf(LiveIconPack.SETTING_PACK, Keys.THEMED_ICONS, Keys.MONET_SCALE, Keys.GLASS_KEEP_ICONS, Keys.GLASS_DOCK_DIM, Keys.GLASS_WIDGETS,
            ThemedIconColors.SETTING_COLOR, ThemedIconColors.SETTING_INVERT, ThemedIcons.SETTING_THEMED_GLASS,
            ThemedIcons.SETTING_THEMED_GLASS_TONES, ThemedIcons.SETTING_GLASS_GLYPH, LiveIconPack.SETTING_SCALE, LiveIconPack.SETTING_MONOCHROME,
            LiveIconPack.SETTING_TINT, LiveIconPack.SETTING_INVERT, LiveIconPack.SETTING_AUTO_RECOLOR, LiveIconPack.SETTING_REPLACE_BACKGROUND,
            FluxIcons.SETTING, FluxIcons.SETTING_COLOR, FluxIcons.SETTING_SHAPE, FluxIcons.SETTING_RADIUS, FluxIcons.SETTING_SIZE)
        @Volatile private var values: Map<String, String?>? = null
        private var observing = false

        fun of(context: Context): Map<String, String?> = values ?: synchronized(this) {
            values ?: keys.associateWith { Settings.Global.getString(context.contentResolver, it) }.also {
                values = it
                if (!observing) {
                    observing = true
                    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean) { values = null }
                    }
                    keys.forEach { key -> context.contentResolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer) }
                }
            }
        }
    }

    /**
     * After a reboot the launcher binds its icons before the system's themed icons are ready, and
     * glass icons rendered then keep the wrong source until the icons are rebuilt (toggling glass
     * fixed it). Once per boot, with glass on, the icons are marked dirty and the launcher restarts
     * itself the first time the screen goes off or an app covers it after the boot settled.
     */
    private object BootRefresh {
        private const val SETTLED_MS = 45_000L
        private const val MARKER = "zeroxware_glass_boot"
        @Volatile private var done = false
        private var receiver = false
        /** The home screen is in front: a Flux rebuild waits for it to go. */
        @Volatile private var resumed = false
        /** The wallpaper's colours changed under Flux icons: rebuild them once the home screen is left. */
        @Volatile private var fluxStale = false
        /** The launcher's activity, to tell whether it is in sight. */
        private var launcher: java.lang.ref.WeakReference<android.app.Activity>? = null
        /** The icons are marked dirty; the launcher restarts once out of sight ([restartAway]). */
        @Volatile private var restartDue = false

        fun install(loader: ClassLoader) {
            val main = HookDiagnostics.findClass("com.bbk.launcher2.LauncherMain", false, loader)
            FluxIcons.onSeedChanged = { context ->
                if (IconOptions.of(context)[FluxIcons.SETTING] == "1") {
                    if (resumed) fluxStale = true else rebuild(context, "Flux icons rebuilt for the new wallpaper")
                }
            }
            HookBridge.hookAllMethods(main, "onResume", object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    resumed = true
                    (param.thisObject as? android.app.Activity)?.let { launcher = java.lang.ref.WeakReference(it) }
                    if (done || receiver) return
                    val activity = param.thisObject as? android.app.Activity ?: return
                    receiver = true
                    activity.applicationContext.registerReceiver(object : android.content.BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: android.content.Intent) {
                            if (done) runCatching { context.unregisterReceiver(this) } else maybe(context)
                        }
                    }, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF), Context.RECEIVER_EXPORTED)
                }
            })
            HookBridge.hookAllMethods(main, "onStop", object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    resumed = false
                    if (restartDue) {
                        restartAway()
                        return
                    }
                    val context = (param.thisObject as? android.app.Activity)?.applicationContext ?: return
                    if (fluxStale) {
                        fluxStale = false
                        rebuild(context, "Flux icons rebuilt for the new wallpaper")
                        return
                    }
                    maybe(context)
                }
            })
        }

        /** Marks the icons dirty and restarts the launcher, which then renders them anew. */
        private fun rebuild(context: Context, why: String) {
            context.createDeviceProtectedStorageContext().getSharedPreferences("com.bbk.launcher2.prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("icon_in_db_dirty", true).commit()
            HookDiagnostics.applied("OriginOs7IconHook", why)
            restartDue = true
            restartAway()
        }

        /**
         * Kills the launcher, which comes back with its icons rebuilt, if it is still out of sight
         * shortly after. In sight it may be opening an app or taking one home, and killed then, it
         * leaves that app's input sink shown over the whole screen, which then takes no touches:
         * the next onStop tries again. Its window is shown from onStart to onStop.
         */
        private fun restartAway() {
            Handler(Looper.getMainLooper()).postDelayed({
                val shown = launcher?.get()?.window?.decorView?.isShown == true
                if (restartDue && !resumed && !shown) android.os.Process.killProcess(android.os.Process.myPid())
                else HookDiagnostics.event("OriginOs7IconHook", "WAIT", "launcher restart waits until it is out of sight")
            }, 400)
        }

        private fun maybe(context: Context) {
            if (done || android.os.SystemClock.elapsedRealtime() < SETTLED_MS) return
            done = true
            if (Settings.Global.getInt(context.contentResolver, ThemedIcons.SETTING_THEMED_GLASS, 0) != 1) return
            val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).toString()
            val storage = context.createDeviceProtectedStorageContext()
            val marker = java.io.File(storage.filesDir, MARKER)
            if (runCatching { marker.readText() }.getOrNull() == boot) return
            runCatching { marker.writeText(boot) }
            rebuild(context, "glass icons rebuilt once after boot $boot")
        }
    }
}
