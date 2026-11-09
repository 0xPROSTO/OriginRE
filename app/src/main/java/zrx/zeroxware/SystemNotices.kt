package zrx.zeroxware

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.UserHandle
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook.MethodHookParam

/**
 * "App X detected this screenshot" and "copied to the clipboard" notices.
 *
 * Screenshots: vivo's SmartShot calls WindowManagerService.notifyScreenshotListeners after every
 * capture, which wakes the Android 14 screen capture callbacks of the visible apps and returns
 * those apps. system_server hands that list to SystemUI ([ACTION_SCREENSHOT_DETECTED], guarded by
 * a signature permission), where the island hook shows it.
 *
 * Clipboard: vivo kept AOSP's ClipboardListener and its overlay in SystemUI but emptied its
 * start(), so nothing listens. SystemUI either shows its own island card or, in the AOSP mode,
 * feeds the clip to that listener again: the Android copy preview with edit and share.
 */
internal object SystemNotices {
    private const val TAG = "SystemNotices"

    /** 0 off, 1 island card, 2 plain notification. */
    const val SETTING_SCREENSHOT = "zeroxware_screenshot_notice"
    /** 0 off, 1 island card, 2 AOSP copy preview. */
    const val SETTING_CLIPBOARD = "zeroxware_clipboard_notice"

    const val OFF = 0
    const val ISLAND = 1
    const val AOSP = 2

    const val ACTION_SCREENSHOT_DETECTED = "zrx.zeroxware.action.SCREENSHOT_DETECTED"
    const val EXTRA_PACKAGES = "packages"
    /** Held by system_server; only it can send the screenshot list. */
    const val SENDER_PERMISSION = "android.permission.STATUS_BAR_SERVICE"

    fun mode(resolver: ContentResolver, key: String) = Settings.Global.getInt(resolver, key, OFF)

    // ---------------------------------------------------------------- system_server

    fun installSystemServer(loader: ClassLoader) {
        val wms = HookDiagnostics.findClass("com.android.server.wm.WindowManagerService", false, loader)
        HookBridge.hookAllMethods(wms, "notifyScreenshotListeners", object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val apps = (param.result as? List<*>)?.mapNotNull { (it as? ComponentName)?.packageName }?.distinct().orEmpty()
                HookDiagnostics.event(TAG, "CALLBACK", "screenshot listeners: ${apps.joinToString()}")
                if (apps.isEmpty()) return
                val context = systemContext() ?: return
                if (mode(context.contentResolver, SETTING_SCREENSHOT) == OFF) return
                val intent = Intent(ACTION_SCREENSHOT_DETECTED)
                    .setPackage("com.android.systemui")
                    .putExtra(EXTRA_PACKAGES, apps.toTypedArray())
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                // Called over binder from SmartShot: send as the system, not as the caller.
                val identity = Binder.clearCallingIdentity()
                try {
                    val current = runCatching { UserHandle::class.java.getField("CURRENT").get(null) as UserHandle }.getOrDefault(android.os.Process.myUserHandle())
                    context.sendBroadcastAsUser(intent, current)
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            }
        })
    }

    private fun systemContext(): Context? = runCatching {
        val type = HookDiagnostics.findClass("android.app.ActivityThread")
        val thread = type.getMethod("currentActivityThread").invoke(null)
        type.getMethod("getSystemContext").invoke(thread) as Context
    }.getOrNull()

    // ---------------------------------------------------------------- SystemUI

    /** AOSP's ClipboardListener once SystemUI built it; see [installClipboardListener]. */
    @Volatile private var aospListener: Any? = null

    /** Keeps the AOSP listener vivo builds but never starts. */
    fun installClipboardListener(loader: ClassLoader) {
        val type = runCatching { HookDiagnostics.findClass("com.android.systemui.clipboardoverlay.ClipboardListener", false, loader) }.getOrNull() ?: return
        HookBridge.hookAllConstructors(type, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                aospListener = param.thisObject
                HookDiagnostics.event(TAG, "APPLIED", "AOSP clipboard listener kept")
            }
        })
    }

    /** Shows AOSP's copy preview for the current clip; false when SystemUI never built the listener. */
    fun showAospClipboard(): Boolean {
        val listener = aospListener ?: return false
        return runCatching {
            (listener as ClipboardManager.OnPrimaryClipChangedListener).onPrimaryClipChanged()
            true
        }.onFailure { HookDiagnostics.event(TAG, "CALLBACK_ERROR", "AOSP clipboard overlay", it) }.getOrDefault(false)
    }

    /** The app that put the current clip, from ClipboardManager's hidden getPrimaryClipSource(). */
    fun clipSource(clipboard: ClipboardManager): String? = runCatching {
        clipboard.javaClass.getMethod("getPrimaryClipSource").invoke(clipboard) as? String
    }.getOrNull()

    /** A one-line preview of [clip]; dots for clips the copying app marked sensitive (passwords). */
    fun preview(context: Context, clip: ClipData): String? {
        val sensitive = clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        if (sensitive) return "••••••••"
        val item = clip.getItemAt(0) ?: return null
        item.uri?.takeIf { item.text == null }?.let { return if (clip.description?.hasMimeType("image/*") == true) "Изображение" else "Файл" }
        val text = runCatching { item.coerceToText(context) }.getOrNull()?.toString()?.replace(Regex("\\s+"), " ")?.trim()
        return text?.takeIf { it.isNotEmpty() }?.let { if (it.length > MAX_PREVIEW) it.take(MAX_PREVIEW - 1) + "…" else it }
    }

    fun appLabel(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private const val MAX_PREVIEW = 60
}
