package zrx.zeroxware

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.pow

/** Where the launcher's icons come from. */
enum class IconSource { SYSTEM, PALETTE, AOSP_THEMED, PACK }

/** An installed ADW / Nova compatible icon pack. */
data class IconPack(val packageName: String, val label: String, val icon: Drawable)

/** How many apps a source has icons for: [mapped] by its filter, [fallback] by drawable name; a few samples. */
data class IconPreview(val mapped: Int, val fallback: Int, val preview: List<Drawable>) {
    val total: Int get() = mapped + fallback
}

/** PNGs written to [stage], one per package in [packages], out of [total] tried. */
data class StagedIcons(val converted: Int, val total: Int, val skipped: Int, val packages: List<String>, val stage: File)

/**
 * The icon screen's work in the app: finding icon packs, estimating what they cover, and drawing
 * whole icon sets (palette tinted or AOSP themed) as PNGs for vivo's theme folder.
 */
class IconConverter(private val context: Context) {
    private val pm = context.packageManager

    fun installedPacks(): List<IconPack> {
        val ids = LinkedHashSet<String>()
        for (action in PACK_ACTIONS) activities(Intent(action)).forEach { ids.add(it.activityInfo.packageName) }
        return ids.mapNotNull { id ->
            runCatching {
                val app = pm.getApplicationInfo(id, 0)
                IconPack(id, pm.getApplicationLabel(app).toString(), pm.getApplicationIcon(app))
            }.getOrNull()
        }.sortedBy { it.label.lowercase(Locale.getDefault()) }
    }

    /** What [pack] covers: of the installed launcher apps, or of everything it has when [everything]. */
    fun previewPack(pack: IconPack, everything: Boolean): IconPreview {
        val packContext = context.createPackageContext(pack.packageName, Context.CONTEXT_IGNORE_SECURITY)
        val filtered = IconPackFilter.read(packContext, pack.packageName)?.byPackage.orEmpty()
        val named = namedDrawables(pack.packageName, filtered.keys)
        val installed = if (everything) null else launcherPackages()
        val mapped = if (installed == null) filtered else filtered.filterKeys(installed::contains)
        val byName = if (installed == null) named else named.filterKeys(installed::contains)
        val samples = (mapped.values.asSequence() + byName.values.asSequence()).distinct().take(PREVIEW)
            .mapNotNull { IconPackFilter.drawable(packContext, pack.packageName, it) }.toList()
        return IconPreview(mapped.size, byName.size, samples)
    }

    /**
     * Drawables a pack names after packages (`com_example_app`) without listing them in its filter.
     * Platform and support-library leftovers are skipped.
     */
    private fun namedDrawables(packageName: String, listed: Set<String>): Map<String, String> {
        val apk = pm.getApplicationInfo(packageName, 0).sourceDir
        val found = LinkedHashMap<String, String>()
        ZipFile(apk).use { zip ->
            for (entry in zip.entries()) {
                val path = entry.name
                if (!path.startsWith("res/drawable") && !path.startsWith("res/mipmap")) continue
                val file = path.substringAfterLast('/')
                val lower = file.lowercase(Locale.US)
                if (lower.endsWith(".9.png") || listOf(".png", ".webp", ".xml").none(lower::endsWith)) continue
                val name = file.substringBeforeLast('.')
                if (name.startsWith("abc_") || name.startsWith("ic_menu_")) continue
                val target = name.replace('_', '.')
                if (IconPackFilter.isPackageName(target) && target !in listed) found.putIfAbsent(target, name)
            }
        }
        return found
    }

    fun previewPalette(tint: Int, tone: Float): IconPreview {
        val apps = launcherPackages().toList()
        val samples = apps.take(PREVIEW).mapNotNull { app ->
            runCatching { BitmapDrawable(context.resources, paletteIcon(pm.getApplicationIcon(app), tint, tone, PREVIEW_SIZE)) }.getOrNull()
        }
        return IconPreview(0, apps.size, samples)
    }

    fun buildPalette(tint: Int, tone: Float, progress: (Int, Int) -> Unit): StagedIcons =
        convertAll(progress) { app -> paletteIcon(iconFor(app), tint, tone, OUTPUT_SIZE) }

    fun previewThemed(tint: Int?, inverted: Boolean, scale: Float): IconPreview {
        val apps = launcherPackages().toList()
        val samples = apps.take(PREVIEW).mapNotNull { app ->
            runCatching { BitmapDrawable(context.resources, aospIcon(app, pm.getApplicationIcon(app), tint, inverted, scale, PREVIEW_SIZE)) }.getOrNull()
        }
        return IconPreview(apps.size, 0, samples)
    }

    fun buildThemed(tint: Int?, inverted: Boolean, scale: Float, progress: (Int, Int) -> Unit): StagedIcons =
        convertAll(progress) { app -> aospIcon(app, iconFor(app), tint, inverted, scale, OUTPUT_SIZE) }

    /**
     * Draws an icon for every launcher app into a fresh staging folder. vivo's dialer is an
     * activity of the contacts app and reads its own file, so it gets the contacts icon drawn
     * again under its key.
     */
    private fun convertAll(progress: (Int, Int) -> Unit, draw: (String) -> Bitmap): StagedIcons {
        val stage = File(context.getExternalFilesDir(null), "staging").apply { deleteRecursively(); mkdirs() }
        val apps = launcherPackages().toList()
        val done = ArrayList<String>()
        apps.forEachIndexed { index, app ->
            if (IconPackFilter.isPackageName(app) && save(stage, app) { draw(app) }) done.add(app)
            progress(index + 1, apps.size)
        }
        if (SystemGlyphs.DIALER !in done && save(stage, SystemGlyphs.DIALER) { draw(SystemGlyphs.DIALER) }) done.add(SystemGlyphs.DIALER)
        return StagedIcons(done.size, apps.size, apps.size - done.count { it != SystemGlyphs.DIALER }, done, stage)
    }

    private fun save(stage: File, name: String, draw: () -> Bitmap): Boolean = runCatching {
        val bitmap = draw()
        File(stage, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }.isSuccess

    /** The dialer key has no package of its own: its picture is the contacts app's. */
    private fun iconFor(key: String): Drawable =
        pm.getApplicationIcon(if (key == SystemGlyphs.DIALER) "com.android.contacts" else key)

    private fun aospIcon(key: String, icon: Drawable, tint: Int?, inverted: Boolean, scale: Float, size: Int): Bitmap {
        val twin = SystemGlyphs.googleTwin(context, key)
        val source = twin ?: IconArt.liftBackdrop(context, icon)
        val glyph = if (twin == null) SystemGlyphs.glyph(context, key) else null
        return ThemedIcons.renderConverted(context, source, size, tint, inverted, scale, glyph)
    }

    /**
     * The icon in shades of [tint]: brightness with more contrast and a slight gamma, mixed with
     * the colour by [tone] (0..1), which also brightens it.
     */
    private fun paletteIcon(icon: Drawable, tint: Int, tone: Float, size: Int): Bitmap {
        val bitmap = IconArt.rasterize(icon, size)
        val px = IconArt.pixelsOf(bitmap)
        val t = tone.coerceIn(0f, 1f)
        val share = 0.55f + 0.40f * t
        val gain = 0.78f + 0.38f * t
        val vivid = vivid(tint)
        val mult = floatArrayOf(Color.red(vivid) / 255f, Color.green(vivid) / 255f, Color.blue(vivid) / 255f)
            .map { (1f - share + it * share) * gain }
        for (i in px.indices) {
            val a = px[i] ushr 24
            if (a == 0) continue
            val v = ((IconArt.luma(px[i]) - 0.5f) * 1.42f + 0.5f).coerceIn(0f, 1f).toDouble().pow(1.08).toFloat()
            fun ch(k: Int) = (v * mult[k] * 255f).toInt().coerceIn(0, 255)
            px[i] = Color.argb(a, ch(0), ch(1), ch(2))
        }
        bitmap.setPixels(px, 0, size, 0, 0, size, size)
        return bitmap
    }

    /** [color] made more saturated (at least 0.88) and a little brighter, so the tint reads on any icon. */
    private fun vivid(color: Int): Int {
        val hsv = FloatArray(3).also { Color.colorToHSV(color, it) }
        hsv[1] = maxOf(hsv[1] * 1.35f, 0.88f).coerceAtMost(1f)
        hsv[2] = minOf(hsv[2] * 1.08f, 1f)
        return Color.HSVToColor(Color.alpha(color), hsv)
    }

    @Suppress("DEPRECATION")
    private fun activities(intent: Intent): List<ResolveInfo> = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)

    private fun launcherPackages(): Set<String> =
        activities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)).mapTo(LinkedHashSet()) { it.activityInfo.packageName }

    private companion object {
        val PACK_ACTIONS = listOf("org.adw.launcher.THEMES", "com.novalauncher.THEME")
        const val PREVIEW = 8
        const val PREVIEW_SIZE = 192
        /** Size of the PNGs vivo's theme folder gets. */
        const val OUTPUT_SIZE = 620
    }
}
