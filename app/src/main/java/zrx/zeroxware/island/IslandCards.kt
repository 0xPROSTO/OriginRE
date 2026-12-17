package zrx.zeroxware.island

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import zrx.zeroxware.BuildConfig
import zrx.zeroxware.R
import zrx.zeroxware.app.int
import zrx.zeroxware.app.on
import zrx.zeroxware.app.text
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.icons.IconArt
import zrx.zeroxware.systemui.SystemNotices

/**
 * The module's own island cards, posted from SystemUI as SuperX progress cards through
 * [NativeIsland]: the flashlight while it burns, a Bluetooth device that has just connected, and
 * the screenshot and clipboard notices of [SystemNotices].
 */
internal object IslandCards {
    /** Marks vivo's expanded flashlight card, which [Island] swaps for [TorchCard]. */
    const val TORCH_TITLE = "Фонарик"
    /** Extras read by [Island]'s left-side hook: text, a colour icon, or text with no icon. */
    const val LEFT_TEXT = "zeroxware.island.leftText"
    const val LEFT_ICON = "zeroxware.island.leftIcon"
    const val LEFT_BARE = "zeroxware.island.leftNoIcon"

    private const val TAG = "IslandCards"
    private const val SYSTEMUI = "com.android.systemui"

    private const val TORCH = "zeroxware_flashlight"
    private const val BLUETOOTH = "zeroxware_bluetooth"
    private const val SCREENSHOT = "zeroxware_screenshot"
    private const val CLIPBOARD = "zeroxware_clipboard"
    private const val TORCH_ID = 0x4f49
    private const val BLUETOOTH_ID = 0x4f42
    private const val SCREENSHOT_ID = 0x4f53
    private const val CLIPBOARD_ID = 0x4f43

    private const val ACTION_TORCH_OFF = "com.android.systemui.action.ZEROXWARE_FLASHLIGHT_OFF"
    /** Does nothing: vivo opens a card's expanded view only when it has a content intent. */
    private const val ACTION_TORCH_SHOW = "com.android.systemui.action.ZEROXWARE_FLASHLIGHT_SHOW"
    private const val ACTION_BATTERY = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
    private const val EXTRA_BATTERY = "android.bluetooth.device.extra.BATTERY_LEVEL"
    private const val NOTICE_CHANNEL = "zeroxware_notices"

    private const val RETRY_MS = 1_500L
    private const val BLUETOOTH_SHOWN_MS = 5_000L
    private const val BLUETOOTH_SETTLE_MS = 1_200L
    private const val BLUETOOTH_AGAIN_MS = 15_000L
    private const val NOTICE_SHOWN_MS = 4_000L
    private const val PLAIN_NOTICE_MS = 10_000L
    private const val SCREENSHOT_FIRST_MS = 1_500L
    private const val APP_ICON_DP = 48f
    /** Corner radius of app icons on the island, as a share of their side: vivo's island icons and covers. */
    private const val COVER_CORNER = 0.25f
    /** How far, per channel, a pixel may stray from a plain frame and still count as frame. */
    private const val FRAME_TOLERANCE = 40
    private const val LEVEL_SETTLE_MS = 150L

    /** Reposts the shown torch card once its level has settled; set while the torch is watched. */
    @Volatile private var repostTorch: (() -> Unit)? = null
    private val torchLevelWatch = AtomicBoolean(false)

    /** The one torch callback of this process and the plugin loader it posts through. */
    private var torchWatch: Pair<ClassLoader, CameraManager.TorchCallback>? = null
    private val torchReceiver = AtomicBoolean(false)
    private val bluetoothStarted = AtomicBoolean(false)
    private val noticesStarted = AtomicBoolean(false)
    /** The plugin's newest class loader; receivers registered once post through it. */
    @Volatile private var latest: ClassLoader? = null

    fun isOurs(tag: String?) = when (tag) {
        TORCH -> Island.torch()
        BLUETOOTH -> Island.bluetooth()
        SCREENSHOT -> notice(SystemNotices.SETTING_SCREENSHOT)
        CLIPBOARD -> notice(SystemNotices.SETTING_CLIPBOARD)
        else -> false
    }

    fun noticesOn() = notice(SystemNotices.SETTING_SCREENSHOT) || notice(SystemNotices.SETTING_CLIPBOARD)

    private fun notice(key: String) = SettingCache.int(key, SystemNotices.OFF) == SystemNotices.ISLAND

    /** Starts every card for the plugin behind [loader]; waits once if SystemUI has no Application yet. */
    fun start(loader: ClassLoader) {
        if (runCatching { HookDiagnostics.findClass(Island.POLICY, false, loader) }.isFailure) return
        latest = loader
        if (Island.application() == null) Handler(Looper.getMainLooper()).postDelayed({ startNow(loader) }, RETRY_MS)
        else startNow(loader)
    }

    private fun startNow(loader: ClassLoader) {
        val app = Island.application() ?: return
        // The policy lives in SystemUI; the island's own process must not post a second card.
        if (Application.getProcessName() != SYSTEMUI) return
        guard("torch") { watchTorch(app, loader) }
        guard("bluetooth") { if (bluetoothStarted.compareAndSet(false, true)) Bluetooth(app).register() }
        guard("notices") { if (noticesStarted.compareAndSet(false, true)) Notices(app).register() }
    }

    private fun guard(what: String, block: () -> Unit) {
        runCatching(block).onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", what, it) }
    }

    private fun main() = Handler(Looper.getMainLooper())

    // The flashlight

    @Synchronized
    private fun watchTorch(app: Application, loader: ClassLoader) {
        val previous = torchWatch
        if (previous?.first === loader) return
        val torch = Torch(app)
        val camera = torch.id ?: return
        // A reloaded plugin brings a new loader: the old callback would post through a stale policy.
        previous?.let { (_, old) -> guard("torch callback swap") { torch.stopListening(old) } }
        if (torchReceiver.compareAndSet(false, true)) {
            val off = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == ACTION_TORCH_OFF) guard("torch off") { torch.set(false, 0) }
                }
            }
            app.registerReceiver(off, IntentFilter(ACTION_TORCH_OFF).apply { addAction(ACTION_TORCH_SHOW) }, Context.RECEIVER_NOT_EXPORTED)
        }
        val handler = main()
        val repost = Runnable {
            guard("torch level") {
                val card = torchCard(app, torch)
                if (Island.torch() && NativeIsland.isShown(card.key)) NativeIsland.post(loader, card)
            }
        }
        // The card keeps its level in a setting; a burst of changes reposts once, after the last.
        val settle = {
            handler.removeCallbacks(repost)
            handler.postDelayed(repost, LEVEL_SETTLE_MS)
            Unit
        }
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, on: Boolean) {
                if (cameraId != camera) return
                handler.post {
                    guard("torch card") {
                        val card = torchCard(app, torch)
                        if (on && Island.torch()) NativeIsland.post(loader, card) else NativeIsland.take(loader, card.key)
                    }
                }
            }

            /**
             * A new level from the expanded card or vivo's panel: the collapsed capsule's segment
             * follows it. A stepless torch reports only the HAL's coarse level here.
             */
            override fun onTorchStrengthLevelChanged(cameraId: String, newStrengthLevel: Int) {
                if (cameraId == camera) settle()
            }
        }
        torchWatch = loader to callback
        repostTorch = settle
        // [TorchCard] lives in vivo's island process and keeps a stepless brightness only as the
        // finger lifts, with no coarse level change after it: the setting it writes is the sign.
        if (torchLevelWatch.compareAndSet(false, true)) guard("torch level setting") {
            app.contentResolver.registerContentObserver(Settings.Global.getUriFor(torch.levelSetting), false,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        repostTorch?.invoke()
                    }
                })
        }
        guard("torch callback") { torch.listen(callback, handler) }
    }

    private fun torchCard(app: Application, torch: Torch): StatusBarNotification {
        val levels = torch.levels
        val kept = Settings.Global.getInt(app.contentResolver, torch.levelSetting, levels)
        // A stepless torch says its brightness itself, also when vivo's panel set it.
        val level = (if (torch.stepless) torch.level(kept) else kept).coerceIn(1, levels)
        val off = broadcast(app, ACTION_TORCH_OFF)
        return card(app, TORCH, TORCH_ID, R.drawable.ic_flashlight_island, levels, level, byProgress = true, build = {
            setContentIntent(broadcast(app, ACTION_TORCH_SHOW))
            setContentTitle(TORCH_TITLE)
            setContentText(TORCH_TITLE)
        }) {
            putCharSequence("island.superx.leftInfo.content", TORCH_TITLE)
            // The round "off" button on the right of the expanded island.
            putCharSequence("island.superx.rightInfo.capsuleContent", "Выкл.")
            putInt("island.superx.rightInfo.capsuleBgColor", 0x33ffffff)
            putParcelable("island.superx.rightInfo.clickResp", off)
        }
    }

    private fun broadcast(app: Application, action: String) = PendingIntent.getBroadcast(app, TORCH_ID,
        Intent(action).setPackage(app.packageName), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // Bluetooth

    /**
     * Like the iPhone's AirPods pop-up: a device that connects shows its name and battery on the
     * island for a few seconds. A battery report arriving meanwhile (headsets send theirs a moment
     * after the link) updates the card; a disconnect takes it down.
     */
    private class Bluetooth(private val app: Application) : BroadcastReceiver() {
        private val handler = main()
        private val linkedAt = HashMap<String, Long>()
        private var showing: String? = null
        private val hide = Runnable { takeDown() }

        fun register() {
            val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED).apply {
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(ACTION_BATTERY)
            }
            runCatching { app.registerReceiver(this, filter, null, handler, Context.RECEIVER_EXPORTED) }
                .onSuccess { HookDiagnostics.event(TAG, "REGISTERED", "bluetooth receiver") }
                .onFailure { bluetoothStarted.set(false); throw it }
        }

        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            val address = device.address ?: return
            HookDiagnostics.event(TAG, "CALLBACK", "bluetooth ${intent.action?.substringAfterLast('.')}")
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    // Dropping and coming back right after its card is not news.
                    val last = linkedAt[address]
                    if (last != null && SystemClock.uptimeMillis() - last < BLUETOOTH_AGAIN_MS) return
                    // The name and the first battery report settle shortly after the link.
                    handler.postDelayed({
                        linkedAt[address] = SystemClock.uptimeMillis()
                        show(device, battery(device))
                    }, BLUETOOTH_SETTLE_MS)
                }
                ACTION_BATTERY -> {
                    val level = intent.getIntExtra(EXTRA_BATTERY, -1)
                    if (level >= 0 && showing == address) show(device, level)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (showing == address) {
                    handler.removeCallbacks(hide)
                    takeDown()
                }
            }
        }

        private fun show(device: BluetoothDevice, level: Int) {
            val loader = latest ?: return
            if (!Island.bluetooth()) return
            val address = device.address ?: return
            val name = runCatching { device.alias ?: device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: address
            runCatching { BluetoothIsland.remember(app.contentResolver, BluetoothIsland.Device(address, name)) }
            if (address in BluetoothIsland.excluded(app.contentResolver)) return
            guard("bluetooth show") {
                if (showing != null && showing != address) takeDown()
                showing = address
                NativeIsland.post(loader, bluetoothCard(app, name, level))
                handler.removeCallbacks(hide)
                handler.postDelayed(hide, BLUETOOTH_SHOWN_MS)
                HookDiagnostics.applied(TAG, "bluetooth card, battery $level")
            }
        }

        private fun takeDown() {
            if (showing == null) return
            showing = null
            val loader = latest ?: return
            guard("bluetooth hide") { NativeIsland.take(loader, bluetoothCard(app, "", -1).key) }
        }

        /** BluetoothDevice.getBatteryLevel() is hidden; -1 while unknown. */
        private fun battery(device: BluetoothDevice): Int =
            runCatching { device.javaClass.getMethod("getBatteryLevel").invoke(device) as Int }.getOrDefault(-1)
    }

    /** "Galaxy Watch7 (78GN)" → "Galaxy Watch7": the pairing code does not fit the island. */
    private val PAIRING_CODE = Regex("""\s*\([0-9A-Z]{4}\)$""")

    private fun bluetoothCard(app: Application, fullName: String, level: Int): StatusBarNotification {
        val name = fullName.replace(PAIRING_CODE, "").ifEmpty { fullName }
        val known = level in 0..100
        // Tapping opens Bluetooth settings; having a content intent also lets the card expand.
        val settings = PendingIntent.getActivity(app, BLUETOOTH_ID,
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return card(app, BLUETOOTH, BLUETOOTH_ID, R.drawable.ic_bluetooth_island, 100, if (known) level else 100, byProgress = true, build = {
            setContentIntent(settings)
            setContentTitle(name)
            setContentText(if (known) "Подключено · $level %" else "Подключено")
            setShowWhen(false)
            // Collapsed: the rune and the battery on the left, the name on the right.
            setShortCriticalText(name)
        }) {
            if (known) putCharSequence(LEFT_TEXT, "$level %")
        }
    }

    // Screenshot and clipboard notices

    /**
     * Screenshot and clipboard notices ([SystemNotices]). The apps that saw a screenshot come
     * from system_server as a broadcast; the clipboard is watched here in SystemUI.
     */
    private class Notices(private val app: Application) {
        private val handler = main()
        private val hides = HashMap<String, Runnable>()
        private var nextStage: Runnable? = null

        fun register() {
            val screenshots = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onScreenshot(intent)
            }
            guard("screenshot receiver") {
                app.registerReceiver(screenshots, IntentFilter(SystemNotices.ACTION_SCREENSHOT_DETECTED),
                    SystemNotices.SENDER_PERMISSION, handler, Context.RECEIVER_EXPORTED)
            }
            val clipboard = app.getSystemService(ClipboardManager::class.java) ?: return
            clipboard.addPrimaryClipChangedListener { onClip(clipboard) }
            HookDiagnostics.event(TAG, "REGISTERED", "screenshot and clipboard notices")
        }

        private fun onScreenshot(intent: Intent) {
            val apps = intent.getStringArrayExtra(SystemNotices.EXTRA_PACKAGES)?.toList().orEmpty()
            if (apps.isEmpty()) return
            val names = apps.map { SystemNotices.appLabel(app, it) }
            val text = names.joinToString(", ") + if (names.size == 1) " обнаружило создание скриншота" else " обнаружили создание скриншота"
            val title = "Скриншот обнаружен"
            when (SystemNotices.mode(app.contentResolver, SystemNotices.SETTING_SCREENSHOT)) {
                SystemNotices.ISLAND -> {
                    // Two beats, like the iPhone: "Скриншот · обнаружен" around the camera, then
                    // the first app's icon and who saw it.
                    nextStage?.let(handler::removeCallbacks)
                    val icon = appIcon(apps[0])
                    show(SCREENSHOT, SCREENSHOT_ID, R.drawable.ic_screenshot_island, title, text, "обнаружен",
                        left = "Скриншот", shownMs = SCREENSHOT_FIRST_MS + NOTICE_SHOWN_MS)
                    val second = Runnable {
                        nextStage = null
                        show(SCREENSHOT, SCREENSHOT_ID, R.drawable.ic_screenshot_island, title, text,
                            if (names.size == 1) names[0] else "${names.size} прил.", leftIcon = icon)
                    }
                    nextStage = second
                    handler.postDelayed(second, SCREENSHOT_FIRST_MS)
                }
                SystemNotices.AOSP -> plain(SCREENSHOT_ID, R.drawable.ic_screenshot_island, title, text)
            }
        }

        private fun onClip(clipboard: ClipboardManager) {
            when (SystemNotices.mode(app.contentResolver, SystemNotices.SETTING_CLIPBOARD)) {
                SystemNotices.OFF -> return
                SystemNotices.AOSP -> {
                    if (!SystemNotices.showAospClipboard()) HookDiagnostics.event(TAG, "NOT_FOUND", "AOSP clipboard listener")
                    return
                }
            }
            val clip = runCatching { clipboard.primaryClip }
                .onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "clipboard read", it) }.getOrNull()
            // A locked phone keeps the clip to itself (null): the card then only says it was copied.
            val preview = clip?.let { SystemNotices.preview(app, it) } ?: "Скопировано в буфер обмена"
            val title = SystemNotices.clipSource(clipboard)?.let { "Скопировано из «${SystemNotices.appLabel(app, it)}»" } ?: "Скопировано"
            show(CLIPBOARD, CLIPBOARD_ID, R.drawable.ic_clipboard_island, title, preview, "Скопировано")
        }

        private fun show(tag: String, id: Int, icon: Int, title: String, text: String, short: String,
                         left: String? = null, leftIcon: Icon? = null, shownMs: Long = NOTICE_SHOWN_MS) {
            val loader = latest ?: return
            guard("$tag card") {
                val card = noticeCard(app, tag, id, icon, title, text, short, left, leftIcon)
                hides.remove(tag)?.let(handler::removeCallbacks)
                NativeIsland.post(loader, card)
                val hide = Runnable {
                    hides.remove(tag)
                    guard("$tag hide") { NativeIsland.take(loader, card.key) }
                }
                hides[tag] = hide
                handler.postDelayed(hide, shownMs)
                HookDiagnostics.applied(TAG, "$tag card")
            }
        }

        /** The Android way: an ordinary heads-up notification from SystemUI. */
        private fun plain(id: Int, icon: Int, title: String, text: String) = guard("plain notice") {
            val manager = app.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(NOTICE_CHANNEL) == null)
                manager.createNotificationChannel(NotificationChannel(NOTICE_CHANNEL, "ZeroXWare", NotificationManager.IMPORTANCE_HIGH))
            manager.notify(SCREENSHOT, id, Notification.Builder(app, NOTICE_CHANNEL)
                .setSmallIcon(Icon.createWithResource(BuildConfig.APPLICATION_ID, icon))
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setTimeoutAfter(PLAIN_NOTICE_MS)
                .build())
        }

        /** [pkg]'s launcher icon as a bitmap the island can show. */
        private fun appIcon(pkg: String): Icon? = runCatching {
            val size = (app.resources.displayMetrics.density * APP_ICON_DP).toInt().coerceAtLeast(1)
            Icon.createWithBitmap(coverIcon(lightIcon(pkg) ?: app.packageManager.getApplicationIcon(pkg), size))
        }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "icon of $pkg", it) }.getOrNull()

        /**
         * [pkg]'s icon from its day resources. SystemUI runs in night mode, where Google's adaptive
         * icons bring a black plate: on the black island only the glyph inside would show.
         */
        private fun lightIcon(pkg: String): Drawable? = runCatching {
            val pm = app.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            val day = Configuration(app.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
            }
            pm.getResourcesForApplication(info, day).getDrawableForDensity(info.icon, app.resources.displayMetrics.densityDpi, null)
        }.getOrNull()
    }

    /**
     * [icon] filling a square with rounded corners like a track cover on the island: adaptive
     * icons edge to edge from their layers, others with their transparent margin cut away.
     */
    private fun coverIcon(icon: Drawable, size: Int): Bitmap {
        val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(square)
        if (icon is AdaptiveIconDrawable) {
            // Layers are 108 units with the 72 in the middle visible: a quarter of the side spills over each edge.
            val bleed = size / 4
            for (layer in listOfNotNull(icon.background, icon.foreground)) {
                layer.setBounds(-bleed, -bleed, size + bleed, size + bleed)
                layer.draw(canvas)
            }
        } else {
            val drawn = IconArt.rasterize(icon, size)
            val inside = IconArt.box(IconArt.pixelsOf(drawn), size, 40)?.rect ?: Rect(0, 0, size, size)
            canvas.drawBitmap(drawn, inside, Rect(0, 0, size, size), Paint(Paint.FILTER_BITMAP_FLAG))
            drawn.recycle()
        }
        dropPlainFrame(square)
        // The square painted through a rounded rectangle: only its inside lands, the corners stay clear.
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val corner = size * COVER_CORNER
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        Canvas(out).drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), corner, corner, paint)
        square.recycle()
        return out
    }

    /**
     * vivo themes can put an app's own icon, plate and all, on a plain plate of their own (black in
     * the dark): on the island that frame vanishes and the sharp inner plate is what shows. When a
     * plain frame surrounds a roughly square picture, the picture is stretched over [square].
     */
    private fun dropPlainFrame(square: Bitmap) {
        val size = square.width
        val px = IconArt.pixelsOf(square)
        val frame = px[size / 40 * size + size / 40]
        if (frame ushr 24 < 200) return
        fun differs(c: Int): Boolean {
            val d = maxOf(abs((c ushr 16 and 0xFF) - (frame ushr 16 and 0xFF)), abs((c ushr 8 and 0xFF) - (frame ushr 8 and 0xFF)),
                abs((c and 0xFF) - (frame and 0xFF)), abs((c ushr 24) - (frame ushr 24)))
            return d > FRAME_TOLERANCE
        }
        var x0 = size; var y0 = size; var x1 = -1; var y1 = -1
        for (y in 0 until size) for (x in 0 until size) if (differs(px[y * size + x])) {
            if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        if (x1 < 0) return
        val w = x1 - x0 + 1
        val h = y1 - y0 + 1
        // No frame to speak of, or a wide or tall picture that stretching would distort.
        if (maxOf(w, h) > size * 0.94f || minOf(w, h) < maxOf(w, h) * 0.85f) return
        val inner = Bitmap.createBitmap(square, x0, y0, w, h)
        Canvas(square).apply {
            drawColor(0, PorterDuff.Mode.CLEAR)
            drawBitmap(inner, null, Rect(0, 0, size, size), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        inner.recycle()
    }

    /** A short-lived notice: the rune (or [left]) on the left, [short] on the right, [title] and [text] expanded. */
    private fun noticeCard(app: Application, tag: String, id: Int, icon: Int, title: String, text: String, short: String,
                           left: String?, leftIcon: Icon?) =
        card(app, tag, id, icon, 100, 100, byProgress = false, build = {
            setContentTitle(title)
            setContentText(text)
            setShowWhen(false)
            setShortCriticalText(short)
        }) {
            if (left != null) putCharSequence(LEFT_TEXT, left)
            when {
                leftIcon != null -> putParcelable(LEFT_ICON, leftIcon)
                left != null -> putBoolean(LEFT_BARE, true)
            }
        }

    /**
     * A ProgressStyle card from SystemUI, the shape vivo's SuperX policy takes: one segment of
     * [segment] filled to [value], business type 1, and the rune as the left icon.
     */
    private fun card(app: Application, tag: String, id: Int, icon: Int, segment: Int, value: Int, byProgress: Boolean,
                     build: Notification.Builder.() -> Unit, extras: Bundle.() -> Unit): StatusBarNotification {
        val uid = app.packageManager.getApplicationInfo(SYSTEMUI, 0).uid
        val rune = Icon.createWithResource(BuildConfig.APPLICATION_ID, icon)
        val style = Notification.ProgressStyle()
            .addProgressSegment(Notification.ProgressStyle.Segment(segment))
            .setProgress(value)
        if (byProgress) style.setStyledByProgress(true)
        val notification = Notification.Builder(app, tag)
            .setSmallIcon(rune)
            .setStyle(style)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply(build)
            .build()
        notification.extras.apply {
            putString(Notification.EXTRA_TEMPLATE, IslandProgress.PROGRESS_STYLE)
            putInt("progress_style_business_type", 1)
            putString("island.superx.landingInfo", SYSTEMUI)
            putParcelable("island.superx.leftInfo.icon", rune)
            extras()
        }
        @Suppress("DEPRECATION") // SystemUI builds its own records with this constructor too
        return StatusBarNotification(SYSTEMUI, SYSTEMUI, id, tag, uid, 0, 0, notification,
            UserHandle.getUserHandleForUid(uid), System.currentTimeMillis())
    }
}
