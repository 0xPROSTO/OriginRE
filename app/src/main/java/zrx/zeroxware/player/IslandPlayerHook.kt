package zrx.zeroxware.player

import android.content.Context
import android.content.res.Resources
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.lang.reflect.Field
import zrx.zeroxware.app.Keys
import zrx.zeroxware.app.inset
import zrx.zeroxware.app.on
import zrx.zeroxware.core.ClassWatcher
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.VivoPlugin

/**
 * Spotify in vivo's Origin player (the island card and the lock screen card). The player is
 * musicwidgetmix's MusicControlPanelView, inflated from a package context of
 * com.vivo.musicwidgetmix: by SystemUI for the lock screen and by vivo's plugin in its own
 * com.vivo.systemuiplugin:island process for the island. Its controls talk to the musicwidgetmix
 * service, which has no like for Spotify and no shuffle at all. Both come from Spotify's own media
 * session instead: SystemUI and the plugin (same uid) may read every session
 * (MEDIA_CONTENT_CONTROL), and Spotify publishes like, shuffle and repeat as custom actions whose
 * icon names tell their state.
 *
 * - Likes: the heart shows and toggles the "add to / remove from collection" action.
 * - Playback mode (island and the full player of the control center): the app icon becomes the
 *   current mode, and a tap moves on to the next one: in order -> repeat -> repeat one -> shuffle
 *   -> smart shuffle -> in order.
 *
 * The full player that the control center card opens is a window (MusicCard) of the
 * com.vivo.musicwidgetmix app itself, which holds MEDIA_CONTENT_CONTROL as well.
 */
object IslandPlayerHook {
    private const val SPOTIFY = "com.spotify.music"
    private const val PANEL = "com.vivo.musicwidgetmix.view.MusicControlPanelView"
    private const val BASE_PANEL = "com.vivo.musicwidgetmix.view.BaseMusicControlPanelView"
    private const val BASE_ITEM = "com.vivo.musicwidgetmix.view.BaseMenuItemView"
    private const val ISLAND_VIEW = 5
    /** The control center's Origin player: musicmixcard's own, obfuscated copy of the panel. */
    private const val MIX_PANEL = "com.vivo.musicmixcard.view.MusicControlPanelView"
    private const val MIX_PACKAGE = "com.vivo.musicmixcard"
    private const val PLAYER_PACKAGE = "com.vivo.musicwidgetmix"
    private val MANAGERS = listOf(
        "com.vivo.island.music.RemoteMusicManager",
        "com.vivo.systemuiplugin.keyguard.legacy.keyguard.presenter.remotewidget.KeyguardMusicWidgetManager"
    )

    private val hookedClasses = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Class<*>, Boolean>())
    private val panels = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    private val main = Handler(Looper.getMainLooper())
    private val mixPackages = java.util.Collections.synchronizedMap(java.util.WeakHashMap<View, String>())
    @Volatile private var fields: PanelFields? = null
    private var refreshing = false
    private var forcing = false

    /** SystemUI: the lock screen card, from vivo's plugin once SystemUI loads it. */
    fun install() = VivoPlugin.onLoaded(::hookManagers)

    /** The island card lives in the plugin's own process (com.vivo.systemuiplugin:island). */
    fun installIsland(loader: ClassLoader) = hookManagers(loader)

    /** com.vivo.musicwidgetmix: the full player, the panel class loaded by the app itself. */
    fun installMusicCard(loader: ClassLoader) {
        musicCard = true
        installPanel(loader)
    }

    /** In vivo's music card app every panel is the full player, whatever its view type. */
    @Volatile private var musicCard = false

    /**
     * SystemUI: the control center card and the Origin player it opens. Their panel is obfuscated,
     * so only its public setters keep their names; the buttons are found by their view ids and the
     * clicks caught in its onClick.
     */
    fun installMixCard() = ClassWatcher.watch(MIX_PANEL, null, ::hookMixPanel)

    private fun hookMixPanel(panel: Class<*>) {
        val refresh = object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) = refresh(param.thisObject as View)
        }
        HookBridge.hookAllMethods(panel, "setMusicAppInfo", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                (param.args.firstOrNull() as? String)?.let { mixPackages[param.thisObject as View] = it }
            }
            override fun afterSafe(param: MethodHookParam) = refresh(param.thisObject as View)
        })
        HookBridge.hookAllMethods(panel, "setIsPlaying", refresh)
        HookBridge.hookAllMethods(panel, "setFavorite", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                if (!forcing && likeActive(view)) Spotify.state(view.context)?.let { param.args[0] = it.liked }
            }
            override fun afterSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                if (!likeActive(view)) return
                mixItem(view, "menu_favorite")?.alpha = 1f
                whiteHeart(view, true)
            }
        })
        HookBridge.hookAllMethods(panel, "onClick", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                val clicked = param.args.firstOrNull() as? View ?: return
                when {
                    clicked === mixItem(view, "menu_favorite") && likeActive(view) -> {
                        param.result = null
                        toggleLike(view)
                    }
                    clicked === mixItem(view, "menu_media") && modeActive(view) -> {
                        param.result = null
                        nextMode(view)
                    }
                }
            }
        })
        HookDiagnostics.applied("IslandPlayerHook", "control center player hooks installed")
    }

    private fun mixItem(panel: View, name: String): View? {
        val id = panel.resources.getIdentifier(name, "id", MIX_PACKAGE)
        return if (id == 0) null else panel.findViewById(id)
    }

    private fun isMix(view: View) = view.javaClass.name == MIX_PANEL

    private fun hookManagers(loader: ClassLoader) {
        MANAGERS.forEach { name ->
            val type = VivoPlugin.find(loader, name) ?: return@forEach
            if (!synchronized(hookedClasses) { hookedClasses.add(type) }) return@forEach
            val widgetContext = runCatching { type.getDeclaredField("mWidgetContext").apply { isAccessible = true } }.getOrNull() ?: return@forEach
            HookBridge.hookAllMethods(type, "init", object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) {
                    val context = widgetContext.get(param.thisObject) as? Context ?: return
                    installPanel(context.classLoader)
                }
            })
        }
    }

    private class PanelFields(base: Class<*>, item: Class<*>) {
        val viewType: Field = base.field("viewType")
        val pkgName: Field = base.field("pkgName")
        val media: Field = base.field("mMediaItemView")
        val favoriteItem: Field = base.field("mFavoriteItemView")
        val favoriteAlpha: Field = base.field("mFavoriteAlpha")
        val itemImage: Field = item.field("mItemIv")

        private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }
    }

    private fun installPanel(loader: ClassLoader) {
        val panel = HookDiagnostics.findClass(PANEL, false, loader)
        if (!synchronized(hookedClasses) { hookedClasses.add(panel) }) return
        val base = HookDiagnostics.findClass(BASE_PANEL, false, loader)
        val item = HookDiagnostics.findClass(BASE_ITEM, false, loader)
        fields = PanelFields(base, item)
        val refresh = object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) = refresh(param.thisObject as View)
        }
        keepHeartWhite(loader, item)
        HookBridge.hookAllMethods(base, "setMusicAppInfo", refresh)
        HookBridge.hookAllMethods(panel, "setPanelStyle", refresh)
        HookBridge.hookAllMethods(panel, "setIsPlaying", refresh)
        HookBridge.hookAllMethods(panel, "isFavoriteEnable", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (likeActive(param.thisObject as View)) param.result = true
            }
        })
        HookBridge.hookAllMethods(panel, "setFavorite", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                if (!forcing && likeActive(view)) Spotify.state(view.context)?.let { param.args[0] = it.liked }
            }

            override fun afterSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                if (likeActive(view)) whiteHeart(view, true)
            }
        })
        HookBridge.hookAllMethods(panel, "onFavoriteItemClick", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                if (!likeActive(view)) return
                param.result = null
                toggleLike(view)
            }
        })
        HookBridge.hookAllMethods(panel, "onMediaItemClick", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val view = param.thisObject as View
                if (!modeActive(view)) return
                param.result = null
                nextMode(view)
            }
        })
        HookDiagnostics.applied("IslandPlayerHook", "player hooks installed")
    }

    private fun toggleLike(view: View) {
        val state = Spotify.state(view.context) ?: return
        val like = state.like ?: return
        Spotify.send(like)
        setFavorite(view, !state.liked)
        HookDiagnostics.applied("IslandPlayerHook", "Spotify like toggled")
    }

    private fun nextMode(view: View) {
        val state = Spotify.state(view.context) ?: return
        state.next()
        view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        HookDiagnostics.applied("IslandPlayerHook", "playback mode switched from ${state.mode}")
    }

    private fun isSpotify(view: View): Boolean =
        (if (isMix(view)) mixPackages[view] else runCatching { fields?.pkgName?.get(view) }.getOrNull()) == SPOTIFY

    private fun likeActive(view: View) = isSpotify(view) && Options.on(view.context, Keys.ISLAND_LIKE)

    /** The island and the control center player; the lock screen card keeps its source switch. */
    private fun modeActive(view: View): Boolean = isSpotify(view) &&
        (isMix(view) || musicCard || fields?.viewType?.getInt(view) == ISLAND_VIEW) &&
        Options.on(view.context, Keys.ISLAND_PLAYBACK_MODE)

    private fun refresh(view: View) {
        if (refreshing) return
        synchronized(panels) { panels.add(view) }
        if (!isSpotify(view)) {
            // The panel may have shown Spotify before: other players keep vivo's red heart.
            runCatching { whiteHeart(view, false) }
            return
        }
        val like = likeActive(view)
        val mode = modeActive(view)
        if (!like && !mode) return
        val state = Spotify.state(view.context) ?: return
        refreshing = true
        try {
            if (like) setFavorite(view, state.liked)
            if (mode) {
                val item: View
                val image: ImageView
                if (isMix(view)) {
                    item = mixItem(view, "menu_media") ?: return
                    image = mixItem(item, "iv_menu_item") as? ImageView ?: return
                } else {
                    val f = fields ?: return
                    item = f.media.get(view) as? View ?: return
                    image = f.itemImage.get(item) as? ImageView ?: return
                }
                // The app icon slot is laid out for a picture of its own: the mode takes the size,
                // scaling and glyph size of the previous track button next to it.
                val prev = (if (isMix(view)) mixItem(view, "menu_prev") else playerItem(view, "menu_prev"))
                    ?.let { if (isMix(view)) mixItem(it, "iv_menu_item") else playerItem(it, "iv_menu_item") } as? ImageView
                prev?.let { matchSlot(image, it) }
                Spotify.modeIcon(view.context, state, prev?.drawable)?.let(image::setImageBitmap)
                item.contentDescription = state.modeName
            }
        } finally {
            refreshing = false
        }
    }

    private fun playerItem(panel: View, name: String): View? {
        val id = panel.resources.getIdentifier(name, "id", PLAYER_PACKAGE)
        return if (id == 0) null else panel.findViewById(id)
    }

    private fun matchSlot(image: ImageView, reference: ImageView) {
        if (image.scaleType != reference.scaleType) image.scaleType = reference.scaleType
        val own = image.layoutParams ?: return
        val ref = reference.layoutParams ?: return
        if (own.width != ref.width || own.height != ref.height) {
            own.width = ref.width
            own.height = ref.height
            image.layoutParams = own
        }
    }

    private fun setFavorite(view: View, liked: Boolean) {
        forcing = true
        try {
            runCatching { view.javaClass.getMethod("setFavorite", Boolean::class.javaPrimitiveType).invoke(view, liked) }
        } finally {
            forcing = false
        }
        if (isMix(view)) mixItem(view, "menu_favorite")?.alpha = 1f
        else {
            val f = fields ?: return
            f.favoriteAlpha.setFloat(view, 1f)
            (f.favoriteItem.get(view) as? View)?.alpha = 1f
        }
        whiteHeart(view, true)
    }

    /** vivo's liked heart is red; for Spotify it is white like the other controls. */
    private fun whiteHeart(view: View, white: Boolean) {
        val image = if (isMix(view)) mixItem(view, "menu_favorite")?.let { mixItem(it, "iv_menu_item") } as? ImageView
            else fields?.let { f -> (f.favoriteItem.get(view) as? View)?.let { f.itemImage.get(it) } } as? ImageView
        image ?: return
        if (white) whitened.add(image) else whitened.remove(image)
        // vivo sets a filter of its own on some cards: ours is told apart by identity.
        if (white && image.colorFilter !== WHITE) image.colorFilter = WHITE
        else if (!white && image.colorFilter === WHITE) image.clearColorFilter()
    }

    /** Hearts kept white, so vivo's colour changes on them are undone. */
    private val whitened = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ImageView, Boolean>())

    /**
     * A like animates the heart's colour to vivo's red: a 167 ms animator sets a colour filter on
     * the item's image every frame, and the item's background setters tint it too. After each of
     * them a heart kept white gets its white filter back, so the animation never shows red.
     */
    private fun keepHeartWhite(loader: ClassLoader, item: Class<*>) {
        val image = item.getDeclaredField("mItemIv").apply { isAccessible = true }
        fun restore(owner: Any?) {
            val view = owner?.let { image.get(it) } as? ImageView ?: return
            if (view in whitened && view.colorFilter !== WHITE) view.colorFilter = WHITE
        }
        val restoreAfter = object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) = restore(param.thisObject)
        }
        HookBridge.hookAllMethods(item, "setImageBackground", restoreAfter)
        HookBridge.hookAllMethods(item, "setImageBackgroundNoneAnimator", restoreAfter)
        runCatching {
            val update = loader.loadClass("$BASE_ITEM\$a")
            val outer = update.declaredFields.first { item.isAssignableFrom(it.type) }.apply { isAccessible = true }
            HookBridge.hookAllMethods(update, "onAnimationUpdate", object : DiagnosticHook() {
                override fun afterSafe(param: MethodHookParam) = restore(outer.get(param.thisObject))
            })
        }.onFailure { HookDiagnostics.event("IslandPlayerHook", "UNSUPPORTED_SIGNATURE", "heart colour animator: $it") }
    }

    private val WHITE = android.graphics.PorterDuffColorFilter(Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN)

    private fun refreshAll() {
        val list = synchronized(panels) { panels.toList() }
        list.forEach { view -> if (view.isAttachedToWindow) refresh(view) }
    }

    /** After a switch changes: vivo restyles the panel (its app icon and heart), then the hooks apply. */
    private fun restyleAll() {
        val list = synchronized(panels) { panels.toList() }
        list.forEach { view ->
            runCatching {
                if (isMix(view)) view.javaClass.getMethod("setMusicAppInfo", String::class.java).invoke(view, mixPackages[view])
                else view.javaClass.getMethod("setPanelStyle").invoke(view)
            }
        }
    }

    /** Spotify's session as SystemUI sees it, kept while it lives. */
    private object Spotify {
        private var controller: MediaController? = null
        private var resources: Resources? = null
        private val names = HashMap<Int, String>()
        private val icons = HashMap<String, Bitmap>()

        private val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) = refreshAll()
            override fun onSessionDestroyed() {
                controller?.unregisterCallback(this)
                controller = null
            }
        }

        fun state(context: Context): State? {
            val session = controller(context) ?: return null
            val actions = session.playbackState?.customActions ?: return null
            var like: PlaybackState.CustomAction? = null
            var liked = false
            var shuffle: PlaybackState.CustomAction? = null
            var shuffleMode = 0
            var repeat: PlaybackState.CustomAction? = null
            var repeatMode = 0
            actions.forEach { action ->
                val icon = name(context, action.icon)
                val key = (icon + " " + action.action).lowercase()
                when {
                    "shuffle" in key -> {
                        shuffle = action
                        shuffleMode = when { "smart" in icon -> 2; "active" in icon -> 1; else -> 0 }
                    }
                    "repeat" in key -> {
                        repeat = action
                        repeatMode = when { "repeat_one" in icon -> 2; "repeat_all" in icon -> 1; else -> 0 }
                    }
                    "check" in icon || "plus" in icon || "heart" in icon || "collection" in key || "like" in key -> {
                        like = action
                        liked = "check" in icon || "heart_active" in icon || "filled" in icon
                    }
                }
            }
            return State(like, liked, shuffle, shuffleMode, repeat, repeatMode)
        }

        fun send(action: PlaybackState.CustomAction) {
            controller?.transportControls?.sendCustomAction(action.action, action.extras)
        }

        /**
         * The current mode's glyph at the size of [reference] (the previous track button's
         * picture), so it lines up with the other controls; 48dp without one.
         */
        fun modeIcon(context: Context, state: State, reference: android.graphics.drawable.Drawable?): Bitmap? {
            val action = state.iconAction ?: return null
            val dim = state.mode == Mode.ORDER
            val fallback = (context.resources.displayMetrics.density * 48).toInt()
            val width = reference?.intrinsicWidth?.takeIf { it > 0 } ?: fallback
            val height = reference?.intrinsicHeight?.takeIf { it > 0 } ?: fallback
            val key = "${action.icon}:$dim:$width:$height"
            icons[key]?.let { return it }
            val res = resources(context) ?: return null
            val drawable = runCatching { res.getDrawable(action.icon, null) }.getOrNull()?.mutate() ?: return null
            // Spotify's vectors carry their own padding, vivo's control glyphs hardly any, but the
            // active modes have a dot under the glyph at the vector's edge: drawn whole, not enlarged.
            val size = minOf(width, height)
            val inset = 0
            val left = (width - size) / 2
            val top = (height - size) / 2
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            drawable.setTint(Color.WHITE)
            drawable.alpha = if (dim) 120 else 255
            drawable.setBounds(left + inset, top + inset, left + size - inset, top + size - inset)
            drawable.draw(Canvas(bitmap))
            icons[key] = bitmap
            return bitmap
        }

        private fun controller(context: Context): MediaController? {
            controller?.let { return it }
            // SystemUI's own context: the panel's is a package context of musicwidgetmix.
            val app = HookDiagnostics.currentApplication() ?: context
            val manager = app.getSystemService(MediaSessionManager::class.java) ?: return null
            val found = runCatching { manager.getActiveSessions(null) }.getOrNull()?.firstOrNull { it.packageName == SPOTIFY } ?: return null
            found.registerCallback(callback, main)
            controller = found
            return found
        }

        private fun resources(context: Context): Resources? = resources ?: runCatching {
            context.packageManager.getResourcesForApplication(SPOTIFY)
        }.getOrNull()?.also { resources = it }

        private fun name(context: Context, id: Int): String = names.getOrPut(id) {
            runCatching { resources(context)?.getResourceEntryName(id) }.getOrNull().orEmpty()
        }
    }

    private enum class Mode { ORDER, REPEAT, REPEAT_ONE, SHUFFLE, SMART_SHUFFLE }

    private class State(
        val like: PlaybackState.CustomAction?,
        val liked: Boolean,
        val shuffle: PlaybackState.CustomAction?,
        val shuffleMode: Int,
        val repeat: PlaybackState.CustomAction?,
        val repeatMode: Int
    ) {
        val mode = when {
            shuffleMode == 2 -> Mode.SMART_SHUFFLE
            shuffleMode == 1 -> Mode.SHUFFLE
            repeatMode == 2 -> Mode.REPEAT_ONE
            repeatMode == 1 -> Mode.REPEAT
            else -> Mode.ORDER
        }
        val iconAction = if (mode == Mode.SHUFFLE || mode == Mode.SMART_SHUFFLE) shuffle else repeat ?: shuffle
        val modeName: String get() = (iconAction?.name ?: mode.name).toString()

        /**
         * Spotify's toggles cycle on their own (shuffle: off, on, smart; repeat: off, all, one),
         * so each step is one toggle, except leaving "repeat one" for shuffle.
         */
        fun next() {
            when {
                shuffleMode != 0 -> shuffle?.let(Spotify::send)
                repeatMode != 2 -> repeat?.let(Spotify::send)
                else -> {
                    repeat?.let(Spotify::send)
                    shuffle?.let(Spotify::send)
                }
            }
        }
    }

    /** The two switches, read once and refreshed when they change. */
    private object Options {
        @Volatile private var values: Map<String, Boolean>? = null

        fun on(context: Context, key: String): Boolean = (values ?: load(context))[key] == true

        @Synchronized private fun load(context: Context): Map<String, Boolean> {
            values?.let { return it }
            val resolver = context.contentResolver
            val keys = listOf(Keys.ISLAND_LIKE, Keys.ISLAND_PLAYBACK_MODE)
            val loaded = keys.associateWith { Settings.Global.getInt(resolver, it, 0) == 1 }
            if (values == null && observed.compareAndSet(false, true)) {
                val observer = object : ContentObserver(main) {
                    override fun onChange(selfChange: Boolean) {
                        values = null
                        restyleAll()
                    }
                }
                keys.forEach { resolver.registerContentObserver(Settings.Global.getUriFor(it), false, observer) }
            }
            values = loaded
            return loaded
        }

        private val observed = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}
