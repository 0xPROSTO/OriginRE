package zrx.zeroxware

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Yandex Maps and Yandex Navigator guidance in vivo's native Origin Island (SuperX v2
 * `DrivingNaviSuperXTemplate`, template 9).
 *
 * Yandex Maps posts its live background guidance as a [Notification.CATEGORY_NAVIGATION]
 * notification whose `contentView` / `bigContentView` RemoteViews carry the maneuver arrow,
 * distance, street/instruction, remaining distance/time/ETA, lane bitmaps and traffic-light
 * countdown. Intercepting [SuperXCapsuleDataController.addAtomIslandElementToShow] turns a
 * private copy of that notification into a native SuperX `NAVIGATION` card for the island while
 * leaving the shade notification untouched and letting vivo's own removal listener clear it.
 */
internal object YandexMapsIsland {
    const val SETTING_ENABLED = "zeroxware_island_yandex_maps"
    const val SETTING_RIGHT = "zeroxware_island_yandex_maps_right"
    const val SETTING_LANES = "zeroxware_island_yandex_maps_lanes"
    const val SETTING_TRAFFIC_LIGHT = "zeroxware_island_yandex_maps_traffic_light"

    const val RIGHT_MANEUVER = 0
    const val RIGHT_TIME = 1
    const val RIGHT_ETA = 2

    internal const val CONTROLLER = "com.vivo.systemuiplugin.superx.statusbar.SuperXCapsuleDataController"

    private const val TAG = "YandexMapsIsland"
    private const val SUPERX = "notification.superx."
    private const val ISLAND = "island.superx."
    private const val TEMPLATE_DRIVING_NAVI = 9
    private const val DISPLAY_ISLAND = 256
    private const val LEFT_TEMPLATE_ICON = 101
    private const val RIGHT_TEMPLATE_TEXT = 102
    private const val ASSIST_BUTTON = 2
    private const val ASSIST_ICON = 3

    private const val ICON_BIG_PX = 128
    private const val ICON_SMALL_PX = 84
    private const val LANE_PX = 64
    private const val ASSIST_ICON_PX = 64
    private const val DEDUPE_WINDOW_MS = 15_000L
    private const val MAX_CAPSULE_CHARS = 14

    private val PACKAGES = setOf("ru.yandex.yandexmaps", "ru.yandex.yandexnavi")
    private val CHANNELS = setOf("bg_notification", "foreground_notification")
    private val LEADING_DISTANCE = Regex("""^(\d+(?:[.,]\d+)?\s*(?:м|км|m|km|ft|mi))\s*[,·—–-]?\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val PURE_DISTANCE = Regex("""^\d+(?:[.,]\d+)?\s*(?:м|км|m|km|ft|mi)$""", RegexOption.IGNORE_CASE)
    private val LANE_IDS = (1..8).map { "lane$it" }

    private val hooked = Collections.synchronizedMap(WeakHashMap<Class<*>, Unit>())
    private val activeKeys = ConcurrentHashMap.newKeySet<String>()
    private val lastPosted = ConcurrentHashMap<String, Posted>()

    private class Posted(val signature: String, val atMs: Long)

    private class ExtractedIcon(val drawable: Drawable, val tinted: Boolean)

    private class TrafficLight(val text: String, val color: Int)

    private class NavData(
        val primaryIcon: ExtractedIcon?,
        val secondaryIcon: ExtractedIcon?,
        val mainHighlight: String,
        val mainNormal: String,
        val subText: String,
        val remainingTime: String?,
        val arrivalTime: String?,
        val lanes: List<Bitmap>,
        val trafficLight: TrafficLight?,
        val iconHash: Int
    )

    fun enabled() = SettingCache.on(SETTING_ENABLED)

    private fun rightMode() = SettingCache.int(SETTING_RIGHT, RIGHT_MANEUVER)
    private fun showLanes() = SettingCache.int(SETTING_LANES, 1) == 1
    private fun showTrafficLight() = SettingCache.int(SETTING_TRAFFIC_LIGHT, 1) == 1

    /** Whether [sbn] is a Yandex Maps / Navigator guidance notification. */
    fun isNavigation(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName !in PACKAGES) return false
        val notification = sbn.notification ?: return false
        return notification.category == Notification.CATEGORY_NAVIGATION || notification.channelId in CHANNELS
    }

    /** True when this module should handle [sbn], so [IslandProgress] skips it. */
    fun handles(sbn: StatusBarNotification) = enabled() && isNavigation(sbn)

    fun forget(key: String) {
        activeKeys.remove(key)
        lastPosted.remove(key)
    }

    fun install(loader: ClassLoader) {
        if (Application.getProcessName() != HookRouter.SYSTEMUI) return
        val controller = runCatching { HookDiagnostics.findClass(CONTROLLER, false, loader) }.getOrNull() ?: return
        if (hooked.putIfAbsent(controller, Unit) != null) return
        val method = controller.diagnosticMethod("addAtomIslandElementToShow", StatusBarNotification::class.java)
        HookBridge.hookMethod(method, object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val sbn = param.args[0] as? StatusBarNotification ?: return
                if (sbn.packageName !in PACKAGES) return
                val key = sbn.key
                if (!enabled()) {
                    if (activeKeys.remove(key)) {
                        lastPosted.remove(key)
                        deleteCard(loader, key)
                    }
                    return
                }
                if (!isNavigation(sbn)) return
                val app = Island.application() ?: return
                val nav = extract(app, sbn) ?: run {
                    // While Yandex Maps is on screen with an active route, it replaces its
                    // guidance notification (same key) with a bare foreground service notice
                    // without RemoteViews. Keep an existing card alive — or register a standby
                    // one on route start — so vivo's IslandGestureManager keeps the package in
                    // Launcher's VivoIslandController and the closing window flies into the
                    // island (vivo's shouldHideIsland hides the pill while the app is on top).
                    if (key in activeKeys) {
                        param.result = null
                        return
                    }
                    standbyData(sbn) ?: return
                }
                val rightText = capsuleRight(nav, rightMode())
                val lanes = if (showLanes()) nav.lanes else emptyList()
                val light = if (showTrafficLight()) nav.trafficLight else null
                val sig = "${nav.mainHighlight}|${nav.mainNormal}|${nav.subText}|$rightText|${nav.iconHash}|${lanes.size}|${light?.text}:${light?.color}"
                val now = SystemClock.uptimeMillis()
                val prev = lastPosted[key]
                if (prev != null && prev.signature == sig && now - prev.atMs < DEDUPE_WINDOW_MS) {
                    param.result = null
                    return
                }
                param.args[0] = buildSuperX(app, sbn, nav, rightText, lanes, light)
                activeKeys.add(key)
                lastPosted[key] = Posted(sig, now)
                HookDiagnostics.applied(TAG, "nav card ${sbn.packageName}: $rightText | ${nav.mainHighlight} ${nav.mainNormal} | ${nav.subText}")
            }
        })
        HookDiagnostics.event(TAG, "REGISTERED", "SuperXCapsuleDataController.addAtomIslandElementToShow")
    }

    private fun deleteCard(loader: ClassLoader, key: String) {
        runCatching {
            val policy = HookDiagnostics.findClass(Island.POLICY, false, loader)
            val delete = policy.diagnosticMethod("sendIslandDelete", String::class.java).apply { isAccessible = true }
            delete.invoke(null, key)
            HookDiagnostics.applied(TAG, "nav card removed")
        }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "delete nav card", it) }
    }

    // ---------------------------------------------------------------- RemoteViews extraction

    private fun extract(app: Application, sbn: StatusBarNotification): NavData? {
        val notification = sbn.notification
        val bigViews = inflateViews(app, notification.bigContentView)
        val smallViews = inflateViews(app, notification.contentView)
        if (bigViews.isEmpty() && smallViews.isEmpty()) return null

        val primary = findIcon(smallViews, bigViews, "primaryIconTinted", true)
            ?: findIcon(smallViews, bigViews, "primaryIcon", false)
            ?: findIcon(smallViews, bigViews, "nextManeuverViewTinted", true)
            ?: findIcon(smallViews, bigViews, "nextManeuverView", false)

        val secondary = findIcon(bigViews, smallViews, "secondaryIconTinted", true)
            ?: findIcon(bigViews, smallViews, "secondaryIcon", false)

        val extras = notification.extras
        val rawTitle = textOf(smallViews, "titleView")
            ?: textOf(bigViews, "titleView")
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val rawDesc = textOf(smallViews, "descriptionView")
            ?: textOf(bigViews, "descriptionView")
        val topDesc = textOf(smallViews, "topDescriptionView")
            ?: textOf(bigViews, "topDescriptionView")
        val gpsWarning = textOf(bigViews, "location_quality_warning")
            ?: textOf(smallViews, "location_quality_warning")

        val remDist = textOf(bigViews, "remainingDistanceView") ?: textOf(smallViews, "remainingDistanceView")
        val remTime = textOf(bigViews, "remainingTimeView") ?: textOf(smallViews, "remainingTimeView")
        val eta = textOf(bigViews, "timeOfArrivalView") ?: textOf(smallViews, "timeOfArrivalView")

        val (highlight, normal) = splitHeadline(rawTitle, rawDesc, topDesc)
        if (highlight.isEmpty() && normal.isEmpty() && primary == null) return null

        val etaLine = listOfNotNull(remDist, remTime, eta).joinToString(" · ")
        val subText = when {
            etaLine.isNotEmpty() -> etaLine
            !gpsWarning.isNullOrEmpty() -> gpsWarning
            !topDesc.isNullOrEmpty() && topDesc != normal && topDesc != highlight -> topDesc
            else -> extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                .takeIf { it != highlight && it != normal }.orEmpty()
        }

        val lanes = extractLanes(bigViews)
        val trafficLight = extractTrafficLight(bigViews, smallViews)
        val iconHash = primary?.drawable?.let(::drawableFingerprint) ?: 0

        return NavData(
            primaryIcon = primary,
            secondaryIcon = secondary,
            mainHighlight = highlight,
            mainNormal = normal,
            subText = subText,
            remainingTime = remTime,
            arrivalTime = eta,
            lanes = lanes,
            trafficLight = trafficLight,
            iconHash = iconHash
        )
    }

    /**
     * Standby card for Yandex Maps's bare foreground guidance notification while the app is open:
     * visually hidden by vivo while the app is in foreground, replaced by the live maneuver card
     * the moment the user minimizes the app, and required so the close animation flies into the
     * island.
     */
    private fun standbyData(sbn: StatusBarNotification): NavData? {
        val notification = sbn.notification
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) == 0) return null
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        return NavData(
            primaryIcon = null,
            secondaryIcon = null,
            mainHighlight = "Навигация",
            mainNormal = "",
            subText = title,
            remainingTime = null,
            arrivalTime = null,
            lanes = emptyList(),
            trafficLight = null,
            iconHash = -1
        )
    }

    private fun splitHeadline(title: String?, desc: String?, topDesc: String?): Pair<String, String> {
        val t = title.orEmpty().trim()
        val d = desc.orEmpty().trim()
        val top = topDesc.orEmpty().trim()
        if (t.isNotEmpty() && d.isNotEmpty()) return t to d
        if (t.contains(" · ")) {
            val idx = t.indexOf(" · ")
            val left = t.substring(0, idx).trim()
            val right = t.substring(idx + 3).trim()
            if (left.isNotEmpty() && right.isNotEmpty()) return left to right
        }
        if (t.isNotEmpty() && d.isEmpty()) {
            val match = LEADING_DISTANCE.matchEntire(t)
            if (match != null) return match.groupValues[1].trim() to match.groupValues[2].trim()
            return t to top
        }
        if (t.isEmpty() && d.isNotEmpty()) return d to top
        return top to ""
    }

    private fun capsuleRight(nav: NavData, mode: Int): String {
        val maneuver = when {
            PURE_DISTANCE.matches(nav.mainHighlight) -> nav.mainHighlight
            nav.mainHighlight.length in 1..MAX_CAPSULE_CHARS -> nav.mainHighlight
            else -> null
        }
        val chosen = when (mode) {
            RIGHT_TIME -> nav.remainingTime ?: nav.arrivalTime ?: maneuver
            RIGHT_ETA -> nav.arrivalTime ?: nav.remainingTime ?: maneuver
            else -> maneuver ?: nav.remainingTime ?: nav.arrivalTime
        } ?: nav.mainHighlight.ifEmpty { nav.mainNormal }.ifEmpty { "Навигация" }
        return if (chosen.length <= MAX_CAPSULE_CHARS) chosen else chosen.take(MAX_CAPSULE_CHARS - 1) + "…"
    }

    private fun inflateViews(app: Application, remote: RemoteViews?): Map<String, View> {
        if (remote == null) return emptyMap()
        val root = runCatching { remote.apply(app, FrameLayout(app)) }
            .onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "inflate RemoteViews", it) }
            .getOrNull() ?: return emptyMap()
        val map = HashMap<String, View>(24)
        collectVisible(root, map)
        return map
    }

    private fun collectVisible(view: View, out: MutableMap<String, View>) {
        if (view.visibility != View.VISIBLE) return
        if (view.id != View.NO_ID) {
            runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()?.let { name ->
                out.putIfAbsent(name, view)
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectVisible(view.getChildAt(i), out)
        }
    }

    private fun textOf(views: Map<String, View>, name: String): String? =
        (views[name] as? TextView)?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    private fun findIcon(first: Map<String, View>, second: Map<String, View>, name: String, tinted: Boolean): ExtractedIcon? {
        val iv = (first[name] as? ImageView)?.takeIf { it.drawable != null }
            ?: (second[name] as? ImageView)?.takeIf { it.drawable != null }
            ?: return null
        return ExtractedIcon(iv.drawable, tinted)
    }

    private fun extractLanes(views: Map<String, View>): List<Bitmap> {
        val out = ArrayList<Bitmap>(8)
        for (name in LANE_IDS) {
            val drawable = (views[name] as? ImageView)?.drawable ?: continue
            val bmp = rasterizeDrawable(drawable, LANE_PX, tintWhite = false, inset = 0.04f)
            if (isDarkAchromatic(bmp)) invertRgb(bmp)
            out.add(bmp)
        }
        return out
    }

    private fun extractTrafficLight(bigViews: Map<String, View>, smallViews: Map<String, View>): TrafficLight? {
        val tv = (bigViews["traffic_light_data_expanded"] as? TextView)
            ?: (bigViews["traffic_light_data"] as? TextView)
            ?: (smallViews["traffic_light_data"] as? TextView)
            ?: return null
        val text = tv.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val bgView = bigViews["traffic_light_expanded"]
            ?: bigViews["traffic_light_view_expanded"]
            ?: bigViews["traffic_light_view"]
            ?: smallViews["traffic_light_view"]
            ?: tv
        val color = sampleTrafficColor(bgView, tv)
        return TrafficLight(text, color)
    }

    private fun sampleTrafficColor(vararg candidates: View): Int {
        for (v in candidates) {
            val d = (v as? ImageView)?.drawable ?: v.background ?: continue
            val bmp = rasterizeDrawable(d, 16, tintWhite = false, inset = 0f)
            val px = bmp.getPixel(8, 8)
            bmp.recycle()
            if (Color.alpha(px) > 120) {
                val r = Color.red(px); val g = Color.green(px); val b = Color.blue(px)
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                if (maxC - minC > 40) return Color.argb(0xFF, r, g, b)
            }
        }
        return 0x33FFFFFF
    }

    // ---------------------------------------------------------------- Icon rendering

    private fun renderManeuverIcon(icon: ExtractedIcon?, size: Int, inset: Float): Icon {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val pad = size * inset
        if (icon != null) {
            val raw = rasterizeDrawable(icon.drawable, size, tintWhite = false, inset = 0f)
            val forceWhite = icon.tinted || isDarkAchromatic(raw)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                if (forceWhite) colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            val p = pad.roundToInt()
            canvas.drawBitmap(raw, null, Rect(p, p, size - p, size - p), paint)
            raw.recycle()
        } else {
            drawFallbackArrow(canvas, size)
        }
        return Icon.createWithBitmap(out)
    }

    private fun drawFallbackArrow(canvas: Canvas, size: Int) {
        val s = size.toFloat()
        val cx = s * 0.5f
        val cy = s * 0.5f
        val path = Path().apply {
            moveTo(cx, cy - s * 0.30f)
            lineTo(cx + s * 0.24f, cy + s * 0.26f)
            lineTo(cx, cy + s * 0.13f)
            lineTo(cx - s * 0.24f, cy + s * 0.26f)
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawPath(path, paint)
    }

    private fun rasterizeDrawable(drawable: Drawable, size: Int, tintWhite: Boolean, inset: Float): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pad = (size * inset).roundToInt()
        val inner = (size - pad * 2).coerceAtLeast(1)
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        val (dw, dh) = if (iw > 0 && ih > 0) {
            val scale = min(inner.toFloat() / iw, inner.toFloat() / ih)
            (iw * scale).roundToInt().coerceAtLeast(1) to (ih * scale).roundToInt().coerceAtLeast(1)
        } else {
            inner to inner
        }
        val left = (size - dw) / 2
        val top = (size - dh) / 2
        val saved = drawable.copyBounds()
        drawable.setBounds(left, top, left + dw, top + dh)
        drawable.draw(canvas)
        drawable.bounds = saved
        if (tintWhite) {
            val tinted = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            }
            Canvas(tinted).drawBitmap(bmp, 0f, 0f, paint)
            bmp.recycle()
            return tinted
        }
        return bmp
    }

    /** True when opaque pixels are grayscale and dark (day-mode icons drawn for a light card). */
    private fun isDarkAchromatic(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        var opaque = 0
        var chromatic = 0
        var sumLum = 0.0
        var maxLum = 0
        for (px in pixels) {
            val a = px ushr 24
            if (a < 80) continue
            opaque++
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            if (max(r, max(g, b)) - min(r, min(g, b)) > 36) chromatic++
            val lum = (r * 77 + g * 150 + b * 29) ushr 8
            sumLum += lum
            if (lum > maxLum) maxLum = lum
        }
        if (opaque < 12) return false
        if (chromatic.toFloat() / opaque > 0.15f) return false
        val avgLum = sumLum / opaque
        return avgLum < 120.0 && maxLum < 170
    }

    private fun invertRgb(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val px = pixels[i]
            val a = px and 0xFF000000.toInt()
            if (a == 0) continue
            val r = 255 - ((px ushr 16) and 0xFF)
            val g = 255 - ((px ushr 8) and 0xFF)
            val b = 255 - (px and 0xFF)
            pixels[i] = a or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    private fun drawableFingerprint(drawable: Drawable): Int {
        val bmp = rasterizeDrawable(drawable, 16, tintWhite = false, inset = 0f)
        val pixels = IntArray(16 * 16)
        bmp.getPixels(pixels, 0, 16, 0, 0, 16, 16)
        bmp.recycle()
        var hash = 1
        for (px in pixels) {
            // Quantize alpha + rough luminance so identical icons hash identically.
            val a = (px ushr 28) and 0xF
            val r = (px ushr 20) and 0xF
            val g = (px ushr 12) and 0xF
            val b = (px ushr 4) and 0xF
            hash = 31 * hash + ((a shl 12) or (r shl 8) or (g shl 4) or b)
        }
        return hash
    }

    // ---------------------------------------------------------------- SuperX v2 card builder

    private fun buildSuperX(
        app: Application,
        source: StatusBarNotification,
        nav: NavData,
        rightText: String,
        lanes: List<Bitmap>,
        light: TrafficLight?
    ): StatusBarNotification {
        val original = source.notification
        val clickIntent = original.contentIntent ?: fallbackLaunchIntent(app, source.packageName)
        val bigIcon = renderManeuverIcon(nav.primaryIcon, ICON_BIG_PX, inset = 0.08f)
        val smallIcon = renderManeuverIcon(nav.primaryIcon, ICON_SMALL_PX, inset = 0.12f)

        val infos = Bundle().apply {
            putParcelable("${SUPERX}infos.dirIcon", bigIcon)
            putString("${SUPERX}infos.mainHighlightText", nav.mainHighlight)
            if (nav.mainNormal.isNotEmpty()) putString("${SUPERX}infos.mainNormalText", nav.mainNormal)
            if (nav.subText.isNotEmpty()) putCharSequence("${SUPERX}infos.dirSubText", nav.subText)
            if (lanes.isNotEmpty()) {
                val laneIcons = ArrayList<Icon>(lanes.size)
                for (bmp in lanes) laneIcons.add(Icon.createWithBitmap(bmp))
                putParcelableArrayList("${SUPERX}infos.laneList", laneIcons)
            }
            when {
                light != null -> {
                    putInt("${SUPERX}infos.dirAssistType", ASSIST_BUTTON)
                    putString("${SUPERX}infos.dirAssistText", light.text)
                    putInt("${SUPERX}infos.dirAssistTextColor", Color.WHITE)
                    putInt("${SUPERX}infos.dirAssistBtnColor", light.color)
                }
                nav.secondaryIcon != null -> {
                    val secBmp = rasterizeDrawable(nav.secondaryIcon.drawable, ASSIST_ICON_PX, tintWhite = nav.secondaryIcon.tinted, inset = 0.08f)
                    if (!nav.secondaryIcon.tinted && isDarkAchromatic(secBmp)) invertRgb(secBmp)
                    putInt("${SUPERX}infos.dirAssistType", ASSIST_ICON)
                    putParcelable("${SUPERX}infos.dirAssistIcon", Icon.createWithBitmap(secBmp))
                }
            }
        }

        val leftInfo = Bundle().apply {
            putParcelable("${ISLAND}leftInfo.icon", smallIcon)
        }
        val rightInfo = Bundle().apply {
            putCharSequence("${ISLAND}rightInfo.content", rightText)
        }
        val landingJson = """{"mPkgName":"${source.packageName}","mType":"app","isDeepLink":false}"""
        val islandBundle = Bundle().apply {
            putInt("${ISLAND}template", TEMPLATE_DRIVING_NAVI)
            putInt("${ISLAND}leftTemplate", LEFT_TEMPLATE_ICON)
            putInt("${ISLAND}rightTemplate", RIGHT_TEMPLATE_TEXT)
            putBundle("${ISLAND}leftInfo", leftInfo)
            putBundle("${ISLAND}rightInfo", rightInfo)
            putInt("${ISLAND}islandClick", 0)
            if (clickIntent != null) putParcelable("${ISLAND}clickResp", clickIntent)
            putString("${ISLAND}landingInfo", landingJson)
            putString("${ISLAND}landingPkg", source.packageName)
            putString("${ISLAND}scene", "NAVIGATION")
            putInt("${ISLAND}priority", 3)
            putBundle("${ISLAND}infos", infos)
        }

        val card = Notification.Builder(app, original.channelId.orEmpty()).run {
            setContentTitle(nav.mainHighlight.ifEmpty { nav.mainNormal })
            setContentText(nav.subText.ifEmpty { nav.mainNormal })
            if (clickIntent != null) setContentIntent(clickIntent)
            setDeleteIntent(original.deleteIntent)
            setWhen(original.`when`)
            setShowWhen(false)
            setOngoing(true)
            setOnlyAlertOnce(true)
            setCategory(Notification.CATEGORY_NAVIGATION)
            (original.smallIcon ?: smallIcon).let(::setSmallIcon)
            build()
        }
        card.extras.apply {
            putInt("${SUPERX}operation", if (source.key in activeKeys) 1 else 0)
            putInt("${SUPERX}template", TEMPLATE_DRIVING_NAVI)
            putString("${SUPERX}scene", "NAVIGATION")
            putInt("${SUPERX}displays", DISPLAY_ISLAND)
            putBoolean("${SUPERX}showNotify", false)
            putBoolean("${SUPERX}islandNotify", false)
            if (clickIntent != null) putParcelable("${SUPERX}clickResp", clickIntent)
            putBundle("${SUPERX}infos", infos)
            putBundle("${SUPERX}island", islandBundle)
        }
        return StatusBarNotification(
            source.packageName, source.opPkg, source.id, source.tag, source.uid, 0, 0,
            card, source.user, source.postTime
        )
    }

    private fun fallbackLaunchIntent(app: Application, pkg: String): PendingIntent? = runCatching {
        val launch = app.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return null
        PendingIntent.getActivity(app, pkg.hashCode(), launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }.getOrNull()
}
