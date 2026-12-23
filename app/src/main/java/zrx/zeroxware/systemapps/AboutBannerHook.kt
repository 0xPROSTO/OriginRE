package zrx.zeroxware.systemapps

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.Size
import android.view.View
import android.widget.ImageView
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.FutureTask
import zrx.zeroxware.app.Keys
import zrx.zeroxware.core.HookDiagnostics

/**
 * Own picture for the OriginOS banner in Settings → About phone. vivo puts the banner
 * (`about_phone_origin_os_img`, a rounded 1248×824 card) into `origin_logo_image` and its soft
 * glow (`about_phone_origin_os_img_bg`, 1440×995) into `origin_logo_image_bg` of
 * `vivo_origin_logo_image_layout`, then sizes the glow from the resources' own bounds. A
 * [SettingsWindows] patch swaps both drawables by view id before a frame, so the obfuscated
 * preference class does not matter; the glow becomes the picture blurred behind the card.
 *
 * The app crops the picture to the banner's aspect and copies it, with root, into Settings' own
 * data directory ([FILE]); [Keys.ABOUT_BANNER] holds its stamp, 0 or missing means vivo's banner.
 * Every change restarts Settings, so the stamp and the picture are read once per process; the
 * picture is decoded off the main thread while Settings starts. An animated picture (GIF,
 * animated WebP) is copied as is: [FILE] then holds it despite the name, the hook crops it while
 * decoding, plays it in a loop and builds the glow from its first frame.
 */
object AboutBannerHook {
    const val FILE = "/data/user_de/0/com.android.settings/files/zeroxware_about_banner.png"
    const val WIDTH = 1248
    const val HEIGHT = 824
    private const val GLOW_WIDTH = 1440
    private const val GLOW_HEIGHT = 995
    /** Glow scale relative to the full-size resource: blurred anyway, a small bitmap is enough. */
    private const val GLOW_SCALE = 0.25f
    private const val GLOW_BLUR = 18f
    private const val GLOW_ALPHA = 150

    /**
     * [card]: the still picture, null for an animation (its frames come from [FILE]);
     * [animation]: one decoded ahead for the first window that shows the banner.
     */
    private class Picture(val card: Bitmap?, val glow: Bitmap, val width: Int, val height: Int, val animated: Boolean, var animation: AnimatedImageDrawable?)
    private class Config(val logo: Int, val background: Int, val stamp: String)

    @Volatile private var preload: FutureTask<Picture?>? = null
    private var picture: Picture? = null
    private var pictureRead = false
    private var config: Config? = null
    private var configRead = false

    fun install() {
        // The file exists only while the own banner is on: no decode for vivo's.
        if (File(FILE).exists()) {
            preload = FutureTask { decode() }.also { Thread(it, "ZeroXWare-about-banner").apply { isDaemon = true }.start() }
        }
        SettingsWindows.add { activity -> config(activity)?.let(::Window) }
        HookDiagnostics.event("AboutBannerHook", "INSTALLED", "SettingsWindows preload=${preload != null}")
    }

    private fun config(activity: Activity): Config? {
        if (configRead) return config
        configRead = true
        val stamp = Settings.Global.getString(activity.contentResolver, Keys.ABOUT_BANNER)
        if (stamp.isNullOrEmpty() || stamp == "0") return null
        val res = activity.resources
        val logo = res.getIdentifier("origin_logo_image", "id", SETTINGS)
        val background = res.getIdentifier("origin_logo_image_bg", "id", SETTINGS)
        if (logo == 0 || background == 0) {
            HookDiagnostics.event("AboutBannerHook", "RESOURCE_MISSING", "origin_logo_image=$logo origin_logo_image_bg=$background")
            return null
        }
        return Config(logo, background, stamp).also { config = it }
    }

    /** The decoded picture, waiting for the preload if it is still running; a failure is kept too. */
    private fun picture(): Picture? {
        if (pictureRead) return picture
        pictureRead = true
        val task = preload
        preload = null
        picture = if (task != null) runCatching { task.get() }.getOrNull() else decode()
        return picture
    }

    /** Decodes [FILE] (the first frame of an animation) and builds the glow; null keeps vivo's banner. */
    private fun decode(): Picture? {
        val file = File(FILE)
        var animated = false
        val bitmap = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                // Software: the glow is drawn from it on a plain Canvas.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                animated = info.isAnimated
                AboutBannerPicture.fit(decoder, info.size)
            }
        }.getOrNull()
        if (bitmap == null) {
            HookDiagnostics.event("AboutBannerHook", "FILE_MISSING", "${file.path} exists=${file.exists()} readable=${file.canRead()}")
            return null
        }
        val glow = glow(bitmap)
        val animation = if (animated) animation() else null
        // An animation draws its own frames: the first one is not kept once the glow is made.
        val card = if (animation != null) null else bitmap
        if (card == null) bitmap.recycle()
        return Picture(card, glow, bitmap.width, bitmap.height, animated, animation)
    }

    /** A fresh looping animation of [FILE]; null keeps the first frame. */
    private fun animation(): AnimatedImageDrawable? {
        val drawable = runCatching {
            ImageDecoder.decodeDrawable(ImageDecoder.createSource(File(FILE))) { decoder, info, _ -> AboutBannerPicture.fit(decoder, info.size) }
        }.onFailure { HookDiagnostics.event("AboutBannerHook", "ANIMATION_FAILED", it.toString()) }.getOrNull()
        return (drawable as? AnimatedImageDrawable)?.apply { repeatCount = AnimatedImageDrawable.REPEAT_INFINITE }
    }

    /** The picture where the card sits inside the glow resource, with transparent margins for the blur. */
    private fun glow(source: Bitmap): Bitmap {
        val w = (GLOW_WIDTH * GLOW_SCALE).toInt()
        val h = (GLOW_HEIGHT * GLOW_SCALE).toInt()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cardW = WIDTH * GLOW_SCALE
        val cardH = HEIGHT * GLOW_SCALE
        val card = RectF((w - cardW) / 2f, (h - cardH) / 2f, (w + cardW) / 2f, (h + cardH) / 2f)
        val radius = cardH * 0.12f
        Canvas(out).apply {
            clipPath(Path().apply { addRoundRect(card, radius, radius, Path.Direction.CW) })
            drawBitmap(source, null, card, Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = GLOW_ALPHA })
        }
        return out
    }

    /** One window: the two banner views, found after a layout, and the drawables put into them. */
    private class Window(val config: Config) : SettingsWindows.Patch {
        private var logo: WeakReference<ImageView>? = null
        private var background: WeakReference<ImageView>? = null
        /** Kept per window: vivo rebinding the banner gets the same drawable, not a new decode. */
        private var ownLogo: Drawable? = null
        private var ownGlow: Drawable? = null
        /** No drawable could be made: vivo's banner stays, without a decode per frame. */
        private var cardFailed = false

        override fun layout(root: View) {
            if (logo?.get()?.isAttachedToWindow != true) logo = (root.findViewById<View>(config.logo) as? ImageView)?.let(::WeakReference)
            if (background?.get()?.isAttachedToWindow != true) background = (root.findViewById<View>(config.background) as? ImageView)?.let(::WeakReference)
        }

        override fun preDraw() {
            // Only a drawable vivo has put is replaced: an empty view stays empty until vivo binds it.
            val logoView = logo?.get()?.takeIf { !cardFailed && it.drawable != null && it.drawable !== ownLogo }
            val glowView = background?.get()?.takeIf { it.drawable != null && it.drawable !== ownGlow }
            if (logoView == null && glowView == null) return
            val picture = picture() ?: return
            if (logoView != null) {
                val own = ownLogo ?: card(logoView, picture).also {
                    ownLogo = it
                    cardFailed = it == null
                }
                if (own != null) {
                    logoView.setImageDrawable(own)
                    (own as? AnimatedImageDrawable)?.start()
                    HookDiagnostics.applied("AboutBannerHook", "banner ${picture.width}x${picture.height} animated=${own is AnimatedImageDrawable} stamp=${config.stamp}")
                }
            }
            if (glowView != null) {
                val own = ownGlow ?: BitmapDrawable(glowView.resources, picture.glow).also { ownGlow = it }
                glowView.scaleType = ImageView.ScaleType.FIT_XY
                glowView.setImageDrawable(own)
                val blur = GLOW_BLUR * glowView.resources.displayMetrics.density
                glowView.setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL))
            }
        }

        /** The preloaded animation goes to the first window; a drawable draws for one view only. */
        private fun card(view: ImageView, picture: Picture): Drawable? {
            picture.animation?.let {
                picture.animation = null
                return it
            }
            if (picture.animated) animation()?.let { return it }
            return picture.card?.let { BitmapDrawable(view.resources, it) }
        }
    }

    private const val SETTINGS = "com.android.settings"
}

/** App side: the picked picture, centre-cropped to the banner's size; an animation is kept as is. */
object AboutBannerPicture {
    /** Thrown from the header callback: an animation is copied as is, its frames are not decoded. */
    private class Animated : RuntimeException(null, null, false, false)

    /** The installed picture the preview shows. */
    fun local(context: android.content.Context) = File(context.filesDir, "about_banner.png")

    /** A prepared picture not installed yet: the preview keeps the old one until root succeeds. */
    private fun pending(context: android.content.Context) = File(context.filesDir, "about_banner.pending")

    /** Scales and centre-crops a decode to exactly the banner size; for an animation every frame.
     * Lives here, not in [AboutBannerHook]: loading the hook object needs the Xposed classes the app lacks. */
    fun fit(decoder: ImageDecoder, size: Size) {
        val scale = maxOf(AboutBannerHook.WIDTH / size.width.toFloat(), AboutBannerHook.HEIGHT / size.height.toFloat())
        val w = maxOf(AboutBannerHook.WIDTH, kotlin.math.ceil(size.width * scale).toInt())
        val h = maxOf(AboutBannerHook.HEIGHT, kotlin.math.ceil(size.height * scale).toInt())
        decoder.setTargetSize(w, h)
        val left = (w - AboutBannerHook.WIDTH) / 2
        val top = (h - AboutBannerHook.HEIGHT) / 2
        decoder.setCrop(Rect(left, top, left + AboutBannerHook.WIDTH, top + AboutBannerHook.HEIGHT))
    }

    /** Writes the picture to the pending file; [commit] makes it the preview's once it is installed. */
    fun prepare(context: android.content.Context, uri: android.net.Uri): File {
        val file = pending(context)
        // Decodes straight to the crop: big photos would cost hundreds of megabytes at full size.
        val decoded = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                if (info.isAnimated) throw Animated()
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                fit(decoder, info.size)
            }
        } catch (_: Animated) {
            null
        }
        if (decoded == null) {
            // Re-encoding would lose the frames: Settings crops the animation itself while decoding.
            val input = checkNotNull(context.contentResolver.openInputStream(uri)) { "Cannot open $uri" }
            input.use { source -> file.outputStream().use { source.copyTo(it) } }
            return file
        }
        try {
            // Settings decodes it while starting: a JPEG is several times smaller and faster than a
            // PNG of a photo. PNG only keeps the transparency of a picture that has some.
            val (format, quality) = if (decoded.hasAlpha()) Bitmap.CompressFormat.PNG to 100 else Bitmap.CompressFormat.JPEG to 95
            file.outputStream().use { check(decoded.compress(format, quality, it)) { "Encode failed" } }
        } finally {
            decoded.recycle()
        }
        return file
    }

    /** After the root install: the pending picture becomes the preview's, or is dropped on failure. */
    fun commit(context: android.content.Context, file: File, installed: Boolean) {
        if (installed) file.renameTo(local(context)) else file.delete()
    }

    /** The installed picture for the preview: a looping animation (started by the view) or a bitmap. */
    fun preview(context: android.content.Context): Drawable? = runCatching {
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(local(context))) { decoder, info, _ -> fit(decoder, info.size) }
    }.getOrNull()?.apply {
        if (this is AnimatedImageDrawable) repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
    }
}
