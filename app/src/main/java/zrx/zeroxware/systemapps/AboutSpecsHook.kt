package zrx.zeroxware.systemapps

import android.app.Activity
import android.provider.Settings
import android.view.View
import android.widget.TextView
import java.lang.ref.WeakReference
import zrx.zeroxware.app.Txt
import zrx.zeroxware.app.row
import zrx.zeroxware.app.text
import zrx.zeroxware.core.HookDiagnostics

/**
 * Own texts for the spec rows of Settings → About phone. Each row of `about_phone_device_info`
 * (`device_info_cpu`, `device_info_ram`, …) shows its value in a child `summary` TextView. Hooks
 * on `TextView.setText` miss these texts (the framework's own calls are compiled as direct jumps),
 * so a [SettingsWindows] patch puts the own text back before a frame whenever vivo sets its value.
 * Only the text on screen changes: system properties and other apps stay vivo's.
 */
object AboutSpecsHook {
    private class Spec(val ids: List<Int>, val text: String)
    private class Config(val info: Int, val summary: Int, val specs: List<Spec>)

    /** Read once per process: applying new texts restarts Settings. */
    private var config: Config? = null
    private var configRead = false

    fun install() = SettingsWindows.add { activity -> config(activity)?.let(::Window) }

    private fun config(activity: Activity): Config? {
        if (configRead) return config
        configRead = true
        val res = activity.resources
        val specs = AboutSpecs.rows.mapNotNull { row ->
            val text = AboutSpecs.decode(Settings.Global.getString(activity.contentResolver, row.key)) ?: return@mapNotNull null
            val ids = row.ids.mapNotNull { name ->
                res.getIdentifier(name, "id", SETTINGS).takeIf { it != 0 }
                    ?: null.also { HookDiagnostics.event("AboutSpecsHook", "RESOURCE_MISSING", name) }
            }
            if (ids.isEmpty()) null else Spec(ids, text)
        }
        if (specs.isEmpty()) return null
        val info = res.getIdentifier("about_phone_device_info", "id", SETTINGS)
        val summary = res.getIdentifier("summary", "id", SETTINGS)
        if (info == 0 || summary == 0) {
            HookDiagnostics.event("AboutSpecsHook", "RESOURCE_MISSING", "about_phone_device_info=$info summary=$summary")
            return null
        }
        HookDiagnostics.event("AboutSpecsHook", "INSTALLED", "specs=${specs.size}")
        return Config(info, summary, specs).also { config = it }
    }

    /** The summary view a spec was found in, and the row id it was found under. */
    private class Found(row: View, val id: Int, text: TextView) {
        val row = WeakReference(row)
        val text = WeakReference(text)
        /** Still the same row on screen: a recycled view under another id must not get the text. */
        fun view(): TextView? {
            val text = text.get() ?: return null
            return text.takeIf { row.get()?.id == id && it.isAttachedToWindow }
        }
    }

    /** One window: the views are looked up after a layout, a frame only compares the kept ones. */
    private class Window(val config: Config) : SettingsWindows.Patch {
        private var container: WeakReference<View>? = null
        private val found = arrayOfNulls<Found>(config.specs.size)
        /** A missing row is logged once per window, never per layout. */
        private val logged = HashSet<Int>()

        override fun layout(root: View) {
            // The whole window is searched only until the rows' container shows up; then only it.
            val box = container?.get()?.takeIf { it.isAttachedToWindow }
                ?: root.findViewById<View>(config.info).also { container = it?.let(::WeakReference) }
            for ((i, spec) in config.specs.withIndex()) {
                if (found[i]?.view() != null) continue
                found[i] = null
                if (box == null) continue
                for (id in spec.ids) {
                    val row = box.findViewById<View>(id) ?: continue
                    val text = row.findViewById<View>(config.summary) as? TextView ?: continue
                    found[i] = Found(row, id, text)
                    break
                }
                if (found[i] == null && logged.add(i)) HookDiagnostics.event("AboutSpecsHook", "ROW_MISSING", entry(root, spec.ids[0]))
            }
        }

        override fun preDraw() {
            for ((i, spec) in config.specs.withIndex()) {
                val view = found[i]?.view() ?: continue
                if (spec.text.contentEquals(view.text)) continue
                view.text = spec.text
                HookDiagnostics.applied("AboutSpecsHook", entry(view, found[i]!!.id))
            }
        }

        private fun entry(view: View, id: Int) = runCatching { view.resources.getResourceEntryName(id) }.getOrDefault(id.toString())
    }

    private const val SETTINGS = "com.android.settings"
}

/**
 * The About phone spec rows, shared by the app and the hook (no Xposed classes here: the app
 * cannot load them). Each text lives hex-encoded in [Row.key]: root writes it through a shell
 * command, and hex keeps spaces, quotes and Cyrillic out of it. Empty or missing keeps vivo's.
 */
object AboutSpecs {
    /** [ids]: every Settings row id this spec can appear under; vivo picks one per device. */
    class Row(val ids: List<String>, name: String, val title: Txt) {
        constructor(id: String, name: String, title: Txt) : this(listOf(id), name, title)
        val key = "zeroxware_about_spec_$name"
    }

    val rows = listOf(
        Row("product_model", "model", Txt("Модель", "Model")),
        Row("device_info_cpu", "cpu", Txt("Процессор", "Processor")),
        Row("device_info_ram", "ram", Txt("ОЗУ", "RAM")),
        Row("device_info_storage", "storage", Txt("Память телефона", "Storage")),
        Row("device_info_storage_compress", "compress", Txt("Сжатие памяти", "Memory compression")),
        // The chip row has a controller per chip family, chosen by vendor properties:
        // X300 shows image_v2 (persist.vivo.displayic.software), X300 Pro image_blue (imagingic.ver).
        Row(listOf("device_info_chip_image_v2", "device_info_chip_image_blue", "device_info_chip",
            "device_info_chip_display", "device_info_chip_v1"), "chip", Txt("Чип", "Chip")),
        Row("device_info_battery", "battery", Txt("Ёмкость батареи", "Battery capacity"))
    )

    fun encode(text: String) = text.toByteArray().joinToString("") { "%02x".format(it) }

    fun decode(value: String?): String? {
        if (value.isNullOrEmpty() || value.length % 2 != 0 || !value.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return String(ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
    }
}
