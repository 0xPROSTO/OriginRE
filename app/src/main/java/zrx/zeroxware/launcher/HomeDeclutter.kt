package zrx.zeroxware.launcher

import android.content.Context
import android.database.ContentObserver
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import zrx.zeroxware.app.on
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.SettingCache
import zrx.zeroxware.core.diagnosticMethod

/**
 * Two bits of vivo's home screen that can go.
 *
 * The app's icon in the corner of a pinned shortcut (a Vector shortcut shows Shell's robot). vivo
 * draws it into the shortcut's icon bitmap (DeformIconSizeStyleManager.createScaleBitmap, x3.b.r,
 * and SquareIcon.La for the small icons of a big folder) when `IEnvironment.T1()` (R1 on
 * 17.0.0.402) says so: the VGC config `launcher_shortcut_bage_show`, true unless the region config
 * turns it off. With [SETTING_SHORTCUT_BADGE] it answers false. Both draws check
 * `T1() || item.Y5()` / `w()`: the second half is the mark of a cloned app, which stays. Icons are
 * drawn when they are bound, so a change shows once the launcher restarts.
 *
 * The plate under the four small icons in the last cell of a big folder (the corner that opens the
 * folder): a bitmap in the folder's colour, the background of `ContainerForPreviewInFolder`, set
 * only through `setBackgroundPreviewDrawable` and read by nothing else. With [SETTING_FOLDER_PLATE]
 * the view keeps no background. The plate is remembered, so the setting applies both ways live.
 */
internal object HomeDeclutter {
    const val SETTING_SHORTCUT_BADGE = "zeroxware_hide_shortcut_badge"
    const val SETTING_FOLDER_PLATE = "zeroxware_hide_folder_plate"

    private const val TAG = "HomeDeclutter"
    private const val ENVIRONMENT = "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain"
    private const val PREVIEW = "com.bbk.launcher2.folder.ContainerForPreviewInFolder"

    /** Each folder corner's plate as vivo set it, to put back when the setting goes off. */
    private val plates = Collections.synchronizedMap(WeakHashMap<View, Drawable?>())
    private val observing = AtomicBoolean(false)

    fun install(loader: ClassLoader) {
        runCatching { installBadge(loader) }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "shortcut badge", it) }
        runCatching { installPlate(loader) }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "folder plate", it) }
    }

    private fun installBadge(loader: ClassLoader) {
        // Before 17.0.0.402 the getter's name is not known: the badge stays.
        val name = LauncherNames.pick(loader, "", "R1", "T1")
        if (name.isEmpty()) {
            HookDiagnostics.event(TAG, "UNSUPPORTED_SIGNATURE", "shortcut badge flag: launcher before 17.0.0.402")
            return
        }
        val method = HookDiagnostics.findClass(ENVIRONMENT, false, loader).diagnosticMethod(name)
        require(method.returnType == Boolean::class.javaPrimitiveType) { "$name returns ${method.returnType}" }
        HookBridge.hookMethod(method, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                if (param.result != true || !SettingCache.on(SETTING_SHORTCUT_BADGE)) return
                param.result = false
                HookDiagnostics.applied(TAG, "shortcut badge off")
            }
        })
        HookDiagnostics.applied(TAG, "shortcut badge flag $ENVIRONMENT.$name")
    }

    private fun installPlate(loader: ClassLoader) {
        val method = HookDiagnostics.findClass(PREVIEW, false, loader)
            .diagnosticMethod("setBackgroundPreviewDrawable", Drawable::class.java)
        HookBridge.hookMethod(method, object : DiagnosticHook() {
            override fun afterSafe(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                plates[view] = param.args[0] as? Drawable
                observe(view.context.applicationContext)
                if (view.background != null && SettingCache.on(SETTING_FOLDER_PLATE)) {
                    view.background = null
                    HookDiagnostics.applied(TAG, "folder plate off")
                }
            }
        })
    }

    /** Puts the plates back, or takes them away, when the setting changes. */
    private fun observe(context: Context) {
        if (!observing.compareAndSet(false, true)) return
        val resolver = context.contentResolver
        runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(SETTING_FOLDER_PLATE), false,
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        val hide = Settings.Global.getInt(resolver, SETTING_FOLDER_PLATE, 0) == 1
                        val live = synchronized(plates) { plates.entries.map { it.key to it.value } }
                        live.forEach { (view, plate) -> view.background = if (hide) null else plate }
                        HookDiagnostics.event(TAG, "APPLIED", "folder plates ${if (hide) "off" else "back"}: ${live.size}", once = false)
                    }
                })
        }.onFailure {
            observing.set(false)
            HookDiagnostics.event(TAG, "NOT_APPLIED", "observe $SETTING_FOLDER_PLATE", it)
        }
    }
}
