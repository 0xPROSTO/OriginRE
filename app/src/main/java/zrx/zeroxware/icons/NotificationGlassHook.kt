package zrx.zeroxware.icons

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import zrx.zeroxware.app.Keys
import zrx.zeroxware.app.glassStyle
import zrx.zeroxware.app.int
import zrx.zeroxware.app.on
import zrx.zeroxware.app.row
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache

/**
 * Glass in notifications. App icons come from vivo's
 * `NotificationImageUtil.getDefaultVivoThemeIcon(Context, String)` (status bar and rows) and are
 * redrawn as glass icons: a white glyph on glass (the Flux or iOS glyphs when the home screen has
 * them picked, else the themed one), or the app's own coloured icon on a glass plate while "keep
 * icons" is on. Like the icon page's glass ([IconLook.glassGlyph]), the glyph does not wait for
 * themed icons on the home screen: following them, the shade turned half colourful with default
 * icons there (an app's own foreground, white for some, coloured for others, vivo's faded picture
 * for apps without one).
 *
 * The rest of a row is switched part by part: system apps' own icons, avatars (conversation and
 * sender pictures, and the large icon vivo shows in the app icon's place) and media previews (big
 * pictures, thumbnails, images in messages). They turn monochrome and see-through. vivo's own
 * glass material under them (a liquid glass switch) was tried and removed at the user's request.
 * A row is decorated whenever it is set up or updated: an update reuses its views (messaging rows
 * even recycle their message groups), which came back in colour otherwise.
 * The settings ask for a SystemUI restart, so they are read once.
 */
object NotificationGlassHook {
    private const val IMAGE_UTIL = "com.vivo.systemui.statusbar.utils.NotificationImageUtil"
    private const val REDRAW_HELPER = "com.vivo.systemui.statusbar.notification.NotificationIconRedrawHelper"
    private const val SUMMARY_RES = "vivo.summaryIconRes"
    private const val SUMMARY_BITMAP = "vivo.summaryIconResBitmap"
    /** Glyph key of summary pictures: matches no app, so the glyph comes from the picture itself. */
    private const val SUMMARY_GLYPH = "zeroxware.summary"
    private const val CONTENT_VIEW = "com.android.systemui.statusbar.notification.row.NotificationContentView"
    private const val ROW = "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"
    private const val IMAGE_MESSAGE = "com.android.internal.widget.MessagingImageMessage"
    private val AVATARS = setOf("conversation_icon", "conversation_face_top", "conversation_face_bottom", "message_icon", "left_icon")
    private val PREVIEWS = setOf("right_icon", "big_picture")
    /** Opacity of see-through avatars and previews: the row's glass shows through them. */
    private const val SEE_THROUGH = 150
    private val cache = android.util.LruCache<String, Bitmap>(48)
    @Volatile private var mode: Int = -1
    private val ours = java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap<Bitmap, Boolean>()))
    private val systemApps = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private class Parts(val system: Boolean, val avatars: Boolean, val previews: Boolean) {
        val any get() = system || avatars || previews
    }
    @Volatile private var parts: Parts? = null

    fun install(loader: ClassLoader) {
        val util = HookDiagnostics.findClass(IMAGE_UTIL, false, loader)
        HookBridge.hookAllMethods(util, "getDefaultVivoThemeIcon", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val original = param.result as? Bitmap ?: return
                if (original.isRecycled) return
                val context = param.args.firstOrNull() as? Context ?: return
                val pkg = param.args.getOrNull(1) as? String ?: return
                val glass = mode(context)
                if (glass == 0) return
                // A plugin without an icon of its own (the watch's, installed by Galaxy Wearable)
                // wears the icon of the app it belongs to. vivo's icon of that app comes from
                // calling the method again: this hook sits that nested call out (a DiagnosticHook
                // runs once per thread), so the glass is drawn here, from the host's picture.
                val hosted = hostOf(context, pkg)?.let { host ->
                    runCatching { (param.method as java.lang.reflect.Method).invoke(param.thisObject, *param.args.clone().also { it[1] = host }) as? Bitmap }
                        .getOrNull()?.takeUnless { it.isRecycled }?.let { host to it }
                }
                val (iconPkg, base) = hosted ?: (pkg to original)
                val style = if (glass == 2) glassStyle() else null
                val key = "$iconPkg:${base.width}:${context.resources.configuration.uiMode}:$style"
                val result = cache.get(key) ?: render(context, iconPkg, base, glass, style)?.also { cache.put(key, it); ours += it } ?: return
                param.result = result
                if (hosted != null) HookDiagnostics.applied("NotificationGlassHook", "plugin wears its host's icon: $pkg -> $iconPkg")
                else HookDiagnostics.applied("NotificationGlassHook", "status bar icon on glass")
            }
        })
        runCatching { installSummaryIcons(loader) }.onFailure { HookDiagnostics.event("NotificationGlassHook", "INSTALL_ERROR", "summary icons", it) }
        runCatching { installPluginIcons(loader) }.onFailure { HookDiagnostics.event("NotificationGlassHook", "INSTALL_ERROR", "plugin icons", it) }
        runCatching { installRowParts(loader) }.onFailure { HookDiagnostics.event("NotificationGlassHook", "INSTALL_ERROR", "row parts", it) }
    }

    /**
     * Each layout of a row (collapsed, expanded, heads-up) is decorated when it is set, and all of
     * them again after every update of the row (`ExpandableNotificationRow.onNotificationUpdated`).
     */
    private fun installRowParts(loader: ClassLoader) {
        val content = HookDiagnostics.findClass(CONTENT_VIEW, false, loader)
        val sbnField = runCatching { content.getField("mSbn") }.getOrNull()
        fun decorateLayout(layout: Any, child: View) {
            val parts = parts(child.context)
            if (!parts.any) return
            val sbn = sbnField?.get(layout) as? android.service.notification.StatusBarNotification
            val system = sbn?.packageName?.let { isSystem(child.context, it) } ?: false
            val picture = !system && sbn?.notification?.getLargeIcon() != null
            decorate(child, parts, system, picture)
        }
        val hook = object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                decorateLayout(param.thisObject, param.args.firstOrNull() as? View ?: return)
            }
        }
        listOf("setContractedChild", "setExpandedChild", "setHeadsUpChild").forEach { HookBridge.hookAllMethods(content, it, hook) }
        val children = listOf("getContractedChild", "getExpandedChild", "getHeadsUpChild").mapNotNull { runCatching { content.getMethod(it) }.getOrNull() }
        val row = HookDiagnostics.findClass(ROW, false, loader)
        val layouts = listOf("mPrivateLayout", "mPublicLayout").mapNotNull { runCatching { row.getField(it) }.getOrNull() }
        if (children.size != 3 || layouts.isEmpty()) {
            HookDiagnostics.event("NotificationGlassHook", "UNSUPPORTED_SIGNATURE", "row layouts: ${children.size} children, ${layouts.size} layouts")
            return
        }
        val updates = HookBridge.hookAllMethods(row, "onNotificationUpdated", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                layouts.forEach { field ->
                    val layout = field.get(param.thisObject) ?: return@forEach
                    children.forEach { getter -> (getter.invoke(layout) as? View)?.let { decorateLayout(layout, it) } }
                }
            }
        })
        HookDiagnostics.applied("NotificationGlassHook", "row updates hooked: ${updates.size}")
    }

    /**
     * [picture]: the row has a large icon, which vivo shows in the app icon's place ("icon") with
     * the app as a small badge, so there "icon" is an avatar, not the app.
     */
    private fun decorate(view: View, parts: Parts, system: Boolean, picture: Boolean) {
        if (view is ImageView) {
            val name = if (view.id != View.NO_ID && view.id ushr 24 != 0x7f) runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() else null
            when {
                name == "icon" && system && parts.system -> systemIcon(view)
                (name in AVATARS || (name == "icon" && picture)) && parts.avatars -> seeThrough(view)
                (name in PREVIEWS || view.javaClass.name == IMAGE_MESSAGE) && parts.previews -> seeThrough(view)
            }
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) decorate(view.getChildAt(i), parts, system, picture)
    }

    /**
     * Monochrome and see-through: the row's glass shows through a grey picture. Done as the view's
     * layer paint, because pictures like big_picture draw their bitmap themselves and ignore the
     * image alpha and colour filter.
     */
    private val MONOCHROME = android.graphics.Paint().apply {
        colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setSaturation(0f) })
        alpha = SEE_THROUGH
    }

    private fun seeThrough(view: ImageView) {
        if (view.layerType != View.LAYER_TYPE_HARDWARE) view.setLayerType(View.LAYER_TYPE_HARDWARE, MONOCHROME)
        HookDiagnostics.applied("NotificationGlassHook", "row picture monochrome see-through")
    }

    /** A system app's own icon on a glass plate like the app icons. */
    private fun systemIcon(view: ImageView) {
        val drawable = view.drawable ?: return
        if ((drawable as? BitmapDrawable)?.bitmap?.let(ours::contains) == true) return
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: view.width.takeIf { it > 0 } ?: return
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: width
        // A hardware bitmap cannot be drawn on a software canvas: copy it out first.
        val hardware = (drawable as? BitmapDrawable)?.bitmap?.takeIf { it.config == Bitmap.Config.HARDWARE }
        val original = if (hardware != null) {
            val copy = hardware.copy(Bitmap.Config.ARGB_8888, false) ?: return
            if (copy.width == width && copy.height == height) copy else Bitmap.createScaledBitmap(copy, width, height, true)
        } else {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                val bounds = drawable.copyBounds()
                drawable.setBounds(0, 0, width, height)
                drawable.draw(Canvas(bitmap))
                drawable.bounds = bounds
            }
        }
        val glass = ThemedIcons.renderGlassKeep(view.context, original)
        if (glass == null) {
            view.imageAlpha = SEE_THROUGH
            return
        }
        ours += glass
        view.setImageBitmap(glass)
        HookDiagnostics.applied("NotificationGlassHook", "system icon on glass")
    }

    private fun isSystem(context: Context, pkg: String): Boolean = systemApps.getOrPut(pkg) {
        val flags = runCatching { context.packageManager.getApplicationInfo(pkg, 0).flags }.getOrDefault(0)
        flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
    }

    private fun parts(context: Context): Parts = parts ?: run {
        val resolver = context.contentResolver
        fun on(key: String) = Settings.Global.getInt(resolver, key, 0) == 1
        Parts(on(Keys.GLASS_NOTIF_SYSTEM), on(Keys.GLASS_NOTIF_AVATARS), on(Keys.GLASS_NOTIF_MEDIA)).also { parts = it }
    }

    /**
     * System apps (battery, USB, downloads) give their rows a picture of their own through
     * `vivo.summaryIconRes` / `vivo.summaryIconResBitmap`, which `createExpandIcon` turns into the
     * row's icon without the vivo theme icon. A themed glyph of the posting app (iManager) would
     * not show what the notification is about, so the picture itself goes on a glass plate: as it
     * is, or with the system icons switch as its own glyph in white (a USB picture is a blue
     * square with a white sign, which would stay a blue square on the glass). The glyph goes on
     * glass even with themed glass icons off on the home screen: without it the themed renderer
     * drew a solid Monet icon (dark plate, tinted glyph), an opaque tile among the glass ones.
     * The status bar gets the same picture in `setRedrawStyleIcon`, which hands it to the
     * StatusBarIconView directly: while it runs, the icon it sets goes on glass too.
     */
    private fun installSummaryIcons(loader: ClassLoader) {
        val helper = HookDiagnostics.findClass(REDRAW_HELPER, false, loader)
        HookBridge.hookAllMethods(helper, "createExpandIcon", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val result = param.result ?: return
                val sbn = sbnOf(param.args.firstOrNull()) ?: return
                if (summaryGlass(result, sbn)) HookDiagnostics.applied("NotificationGlassHook", "summary icon on glass")
            }
        })
        val redrawing = ThreadLocal<android.service.notification.StatusBarNotification?>()
        HookBridge.hookAllMethods(helper, "setRedrawStyleIcon", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) = redrawing.set(sbnOf(param.args.firstOrNull()))
            override fun afterSafe(param: MethodHookParam) = redrawing.remove()
        })
        val iconView = HookDiagnostics.findClass("com.android.systemui.statusbar.StatusBarIconView", false, loader)
        HookBridge.hookAllMethods(iconView, "set", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val sbn = redrawing.get() ?: return
                val icon = param.args.firstOrNull() ?: return
                if (summaryGlass(icon, sbn)) HookDiagnostics.applied("NotificationGlassHook", "status bar summary icon on glass")
            }
        })
    }

    private val ourIcons = java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.graphics.drawable.Icon, Boolean>()))

    private fun sbnOf(entry: Any?): android.service.notification.StatusBarNotification? =
        entry?.let { runCatching { it.javaClass.getField("mSbn").get(it) }.getOrNull() } as? android.service.notification.StatusBarNotification

    /** Puts a system app's own picture in [statusBarIcon] (a StatusBarIcon) on glass. */
    private fun summaryGlass(statusBarIcon: Any, sbn: android.service.notification.StatusBarNotification): Boolean {
        val extras = sbn.notification.extras ?: return false
        val res = extras.getInt(SUMMARY_RES, 0)
        if (res == 0 && !extras.containsKey(SUMMARY_BITMAP)) return false
        val context = HookDiagnostics.currentApplication() ?: return false
        if (mode(context) == 0) return false
        val iconField = runCatching { statusBarIcon.javaClass.getField("icon") }.getOrNull() ?: return false
        val icon = iconField.get(statusBarIcon) as? android.graphics.drawable.Icon ?: return false
        if (icon in ourIcons) return false
        val key = "summary:${parts(context).system}:${sbn.packageName}:$res:${extras.getParcelable(SUMMARY_BITMAP, Bitmap::class.java)?.generationId}:${context.resources.configuration.uiMode}"
        val glass = cache.get(key) ?: run {
            val drawable = icon.loadDrawable(context) ?: return false
            val size = drawable.intrinsicWidth.takeIf { it > 0 } ?: 144
            val original = Bitmap.createBitmap(size, drawable.intrinsicHeight.takeIf { it > 0 } ?: size, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, original.width, original.height)
            drawable.draw(Canvas(original))
            val glyph = if (parts(context).system) {
                ThemedIcons.renderAospThemedLive(context, drawable, SUMMARY_GLYPH, original.width, true, 1f, null, null, original.height, forceGlass = true)
            } else null
            (glyph ?: ThemedIcons.renderGlassKeep(context, original))?.also { cache.put(key, it); ours += it }
        } ?: return false
        iconField.set(statusBarIcon, android.graphics.drawable.Icon.createWithBitmap(glass).also { ourIcons += it })
        return true
    }

    /** 0 off, 1 glass over the app's icon ("keep icons"), 2 a white glyph on glass. */
    private fun mode(context: Context): Int {
        if (mode != -1) return mode
        val resolver = context.contentResolver
        mode = when {
            Settings.Global.getInt(resolver, Keys.GLASS_NOTIFICATIONS, 0) != 1 -> 0
            Settings.Global.getInt(resolver, Keys.GLASS_KEEP_ICONS, 0) == 1 -> 1
            else -> 2
        }
        return mode
    }

    private val hosts = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val shownAsApps: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * vivo's status bar takes an app's icon (`getStatusBarIcon` -> `getDefaultVivoThemeIcon`) only
     * for a package with a home screen icon: `setRedrawStyleIcon` keeps the answer in `showAppCache`,
     * false when `getLaunchIntentForPackage` is null, and then shows the notification's small icon
     * on vivo's black tile. While notification icons are on glass, a plugin with a host ([hostOf])
     * is marked as one with an icon there, so it gets the host's glass icon like every other app.
     */
    private fun installPluginIcons(loader: ClassLoader) {
        val helper = HookDiagnostics.findClass(REDRAW_HELPER, false, loader)
        val shown = helper.getDeclaredField("showAppCache").apply { isAccessible = true }
        val context = helper.getDeclaredField("mContext").apply { isAccessible = true }
        HookBridge.hookAllMethods(helper, "setRedrawStyleIcon", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val pkg = sbnOf(param.args.firstOrNull())?.packageName ?: return
                @Suppress("UNCHECKED_CAST") val cache = shown.get(param.thisObject) as? MutableMap<Any?, Any?> ?: return
                val app = context.get(param.thisObject) as? Context ?: return
                if (mode(app) == 0) {
                    // Glass turned off: vivo decides again.
                    if (shownAsApps.remove(pkg)) cache.remove(pkg)
                    return
                }
                if (cache[pkg] == true || hostOf(app, pkg) == null) return
                cache[pkg] = true
                shownAsApps += pkg
                HookDiagnostics.applied("NotificationGlassHook", "plugin shown with an app icon in the status bar: $pkg")
            }
        })
    }


    /** Stores, installers and file managers install apps for others: their icon is no plugin's. */
    private val NOT_HOSTS = setOf(
        "com.android.vending", "com.bbk.appstore", "com.vivo.appstore", "com.android.packageinstaller",
        "com.google.android.packageinstaller", "com.android.shell", "com.android.filemanager", "com.google.android.apps.nbu.files",
    )

    /**
     * The app a downloaded package without a home screen icon belongs to; null for everything
     * else. Galaxy Wearable installs a plugin per watch (`com.samsung.wearable.watch7plugin`), and
     * the plugin posts the watch's notifications with its own black "Wear" tile.
     *
     * The app that asked for the install (`InstallSourceInfo.originatingPackageName`) says it, but
     * only to a caller holding INSTALL_PACKAGES, which SystemUI does not. Then the host is the
     * downloaded app with an icon, signed with the same key, that declares the most of the
     * permissions the package asks for: Galaxy Wearable declares a dozen of the plugin's, Samsung's
     * Smart Switch (signed alike, it backs the watch up) one. A tie names no host.
     */
    private fun hostOf(context: Context, pkg: String): String? = hosts.getOrPut(pkg) {
        runCatching { findHost(context.packageManager, pkg) }
            .onFailure { HookDiagnostics.event("NotificationGlassHook", "NOT_APPLIED", "plugin host of $pkg", it) }.getOrNull() ?: ""
    }.takeIf { it.isNotEmpty() }

    private fun findHost(pm: PackageManager, pkg: String): String? {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        val app = info.applicationInfo ?: return null
        if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0 || pm.getLaunchIntentForPackage(pkg) != null) return null
        fun hasIcon(host: String) = runCatching { pm.getLaunchIntentForPackage(host) }.getOrNull() != null
        runCatching { pm.getInstallSourceInfo(pkg) }.getOrNull()?.let { source ->
            listOfNotNull(source.originatingPackageName, source.initiatingPackageName)
                .firstOrNull { it != pkg && it !in NOT_HOSTS && hasIcon(it) }?.let { return it }
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val signedAlike = pm.queryIntentActivities(launcher, 0).map { it.activityInfo.applicationInfo }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != pkg }
            .map { it.packageName }.distinct()
            .filter { pm.checkSignatures(pkg, it) == PackageManager.SIGNATURE_MATCH }
        val asked = info.requestedPermissions.orEmpty().toSet()
        val ties = signedAlike.associateWith { host ->
            runCatching { pm.getPackageInfo(host, PackageManager.GET_PERMISSIONS).permissions.orEmpty().count { it.name in asked } }.getOrDefault(0)
        }
        val ranked = ties.entries.sortedByDescending { it.value }
        return ranked.firstOrNull()?.takeIf { it.value > (ranked.getOrNull(1)?.value ?: -1) }?.key.also {
            HookDiagnostics.event("NotificationGlassHook", "HOST", "$pkg: permissions shared with apps signed alike $ties -> $it")
        }
    }

    /** The home screen's glyphs on glass icons (Flux or iOS), null for the themed one; read live, like the launcher does. */
    private fun glassStyle(): FluxIcons.GlassStyle? = FluxIcons.GlassStyle.of(SettingCache.int(ThemedIcons.SETTING_GLASS_GLYPH, 0))

    /**
     * The same glass icon the home screen shows: with Flux or iOS glyphs picked there, the same
     * [ThemedIcons.renderGlassFlux] over vivo's themed bitmap (its plate is the one the launcher
     * gets), else the themed glyph. A package without a launcher activity (a watch plugin) has no
     * component: its own application icon stands in, since vivo's flattened bitmap of it (a black
     * tile) has no glyph to find.
     */
    private fun render(context: Context, pkg: String, original: Bitmap, glass: Int, style: FluxIcons.GlassStyle?): Bitmap? {
        val component = runCatching { context.packageManager.getLaunchIntentForPackage(pkg)?.component }.getOrNull()
        val appIcon = if (component == null) ThemedIcons.rawApplicationIcon(context, pkg) else null
        if (glass == 2) {
            val scale = (Settings.Global.getString(context.contentResolver, Keys.MONET_SCALE)?.toIntOrNull() ?: 100).coerceIn(ThemedIcons.SCALES_TYPED) / 100f
            if (style != null && component != null) {
                ThemedIcons.renderGlassFlux(context, original, component, SystemGlyphs.keyOf(component.packageName, component.className), scale, style)?.let { return it }
            }
            // On glass even when the home screen has no themed glass icons.
            ThemedIcons.renderAospThemedLive(
                context, appIcon ?: BitmapDrawable(context.resources, original), pkg, original.width, true, scale, original, component, original.height,
                forceGlass = true
            )?.let { return it }
        }
        return ThemedIcons.renderGlassKeep(context, original, component, appIcon)
    }
}
