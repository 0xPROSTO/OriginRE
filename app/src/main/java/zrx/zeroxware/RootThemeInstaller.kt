package zrx.zeroxware

import android.content.Context
import java.io.File

data class RootResult(val success: Boolean, val message: String)

class RootThemeInstaller(private val context: Context) {
    fun check(): RootResult = execute("id")

    fun apply(result: ConversionResult, pixelSearchTint: Int?): RootResult = runCatching {
        val script = scriptFile("apply.sh", applyScript())
        val template = templateFile()
        val tint = pixelSearchTint?.toString() ?: "none"
        execute("sh '${script.absolutePath}' '${result.stage.absolutePath}' '${template.absolutePath}' '$tint'")
    }.getOrElse { RootResult(false, it.message ?: "Unable to prepare theme template") }

    fun applyIconPack(packageName: String, autoRecolor: Boolean, replaceBackground: Boolean): RootResult {
        if (!packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) {
            return RootResult(false, "Invalid icon pack package")
        }
        if (runCatching { context.packageManager.getApplicationInfo(packageName, 0) }.isFailure) {
            return RootResult(false, "Icon pack is not installed")
        }
        return execute("settings put global ${LauncherIconPack.SETTING_PACK} '$packageName'; " +
            "settings put global ${LauncherIconPack.SETTING_AUTO_RECOLOR} ${if (autoRecolor) 1 else 0}; " +
            "settings put global ${LauncherIconPack.SETTING_REPLACE_BACKGROUND} ${if (replaceBackground) 1 else 0}; " +
            "settings put global zeroxware_themed_launcher_icons 0; " +
            "settings put system themed_icon_enabled 0; settings put secure themed_icon_enabled 0; " +
            "" +
            "settings put system key_system_color_change \$(date +%s); " +
            "am force-stop com.bbk.launcher2; $MARK_LAUNCHER_ICONS_DIRTY am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null")
    }

    fun setLiveIconPackOptions(autoRecolor: Boolean, replaceBackground: Boolean): RootResult = execute(
        "settings put global ${LauncherIconPack.SETTING_AUTO_RECOLOR} ${if (autoRecolor) 1 else 0}; " +
            "settings put global ${LauncherIconPack.SETTING_REPLACE_BACKGROUND} ${if (replaceBackground) 1 else 0}; " +
            "am force-stop com.bbk.launcher2; $MARK_LAUNCHER_ICONS_DIRTY am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null"
    )

    fun restartLauncher(): RootResult {
        return execute("am force-stop com.bbk.launcher2; am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null")
    }

    fun restartScope(packageName: String): RootResult {
        val command = when (packageName) {
            "android" -> return RootResult(false, "Нужна ручная перезагрузка: автоматический перезапуск Zygote запрещён")
            "com.android.systemui" -> "killall com.android.systemui 2>/dev/null || true"
            "com.vivo.systemuiplugin" -> "am force-stop com.vivo.systemuiplugin; killall com.android.systemui 2>/dev/null || true"
            "com.bbk.launcher2" -> "am force-stop com.bbk.launcher2; am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null"
            else -> "am force-stop '$packageName'"
        }
        return execute(command)
    }

    fun resetIcons(): RootResult {
        return execute("settings delete global ${LauncherIconPack.SETTING_PACK}; settings delete global ${LauncherIconPack.SETTING_AUTO_RECOLOR}; settings delete global ${LauncherIconPack.SETTING_REPLACE_BACKGROUND}; settings delete global zeroxware_pixel_search_aosp_tint; restorecon -RF /data/bbkcore/theme 2>/dev/null || true; am force-stop com.bbk.launcher2; $MARK_LAUNCHER_ICONS_DIRTY am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null")
    }

    /** Writes a catalog setting; [extra] runs right after, before any restart the setting needs. */
    fun put(key: String, value: String, extra: String = ""): RootResult {
        if (!key.matches(Regex("[a-z0-9_]+")) || !value.matches(Regex("-?[0-9A-Za-z_.]*"))) return RootResult(false, "Invalid setting")
        return execute("settings put global $key '$value'; $extra")
    }

    /** Writes a comma-separated list (package names, Bluetooth addresses); an empty one is deleted. */
    fun putList(key: String, value: String): RootResult {
        if (!key.matches(Regex("[a-z0-9_]+")) || !value.matches(Regex("[0-9A-Za-z_.,:]*"))) return RootResult(false, "Invalid setting")
        return execute(if (value.isEmpty()) "settings delete global $key" else "settings put global $key '$value'")
    }

    fun restart(target: Restart): RootResult = execute(target.command)

    /** The hooked processes' diagnostics, see [HookStatus.COMMAND]; other packages' data needs init's namespace. */
    fun hookLogs(): RootResult = executeGlobal(HookStatus.COMMAND)

    fun globalSettings(): RootResult = execute("settings list global")

    /** Lines from [SettingsBackup.importCommand]. */
    fun importGlobal(command: String): RootResult = execute(command)

    /** Copies the prepared About phone banner into Settings' own data and restarts Settings. */
    fun installAboutBanner(file: File, stamp: Long): RootResult {
        val target = AboutBannerHook.FILE
        val directory = File(target).parent
        // Settings may never have made its files directory: create it as Settings' own.
        return executeGlobal("{ [ -d '$directory' ] || { mkdir -p '$directory' && chown 1000:1000 '$directory' && chmod 0771 '$directory' && " +
            "chcon u:object_r:system_app_data_file:s0 '$directory'; }; } && cp '${file.absolutePath}' '$target' && chown 1000:1000 '$target' && chmod 0644 '$target' && " +
            "chcon u:object_r:system_app_data_file:s0 '$target' && settings put global ${Keys.ABOUT_BANNER} $stamp && am force-stop ${HookRouter.SETTINGS}")
    }

    /**
     * Writes hex-encoded About phone spec texts ([AboutSpecs]) and restarts Settings; an empty one is deleted.
     * Goes through init's namespace like the banner: plain `su -c` left the keys unwritten on an X300 Pro.
     * Each row runs on its own: a failed delete of an empty row must not stop the writes after it,
     * and a failed write is echoed into the result message.
     */
    fun setAboutSpecs(values: Map<String, String>): RootResult {
        if (values.any { (key, value) -> !key.matches(Regex("[a-z0-9_]+")) || !value.matches(Regex("[0-9a-f]*")) }) return RootResult(false, "Invalid setting")
        return executeGlobal(values.entries.joinToString("\n") { (key, value) ->
            if (value.isEmpty()) "settings delete global $key >/dev/null 2>&1"
            else "settings put global $key $value || echo \"put $key failed: \$?\""
        } + "\nam force-stop ${HookRouter.SETTINGS}")
    }

    fun resetAboutBanner(): RootResult =
        executeGlobal("rm -f '${AboutBannerHook.FILE}' && settings put global ${Keys.ABOUT_BANNER} 0 && am force-stop ${HookRouter.SETTINGS}")

    /**
     * Runs [command] in init's mount namespace. su started from this app stays in the app's own
     * namespace, where app data isolation hides other packages' directories under /data/user_de.
     */
    private fun executeGlobal(command: String): RootResult = runCatching {
        val process = ProcessBuilder("su", "-c", "nsenter -t 1 -m sh").redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(command); it.newLine() }
        val output = process.inputStream.bufferedReader().readText().trim()
        val code = process.waitFor()
        RootResult(code == 0, output.ifBlank { if (code == 0) "Done" else "Error code $code" })
    }.getOrElse { RootResult(false, it.message ?: "Unable to start su") }

    private fun scriptFile(name: String, content: String): File {
        val directory = File(context.getExternalFilesDir(null), "root")
        directory.mkdirs()
        return File(directory, name).apply {
            writeText(content)
            setReadable(true, false)
            setExecutable(true, false)
        }
    }

    private fun templateFile(): File {
        val directory = File(context.getExternalFilesDir(null), "root")
        directory.mkdirs()
        val file = File(directory, "theme_template.tgz")
        context.assets.open("theme_template.tgz").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        file.setReadable(true, false)
        return file
    }

    private fun execute(command: String): RootResult = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        val code = process.waitFor()
        RootResult(code == 0, output.ifBlank { if (code == 0) "Done" else "Error code $code" })
    }.getOrElse { RootResult(false, it.message ?: "Unable to start su") }

    private fun applyScript() = """
set -eu
STAGE="${'$'}1"
TEMPLATE="${'$'}2"
TINT="${'$'}3"
THEME=/data/bbkcore/theme
ICONS=${'$'}THEME/icons
NEW=${'$'}THEME/.icons_zeroxware_new
[ -d "${'$'}THEME" ]
[ -d "${'$'}STAGE" ]
[ -f "${'$'}TEMPLATE" ]
if [ "${'$'}TINT" = "none" ]; then
  settings delete global zeroxware_pixel_search_aosp_tint
else
  settings put global zeroxware_pixel_search_aosp_tint "${'$'}TINT"
fi
rm -f "${'$'}THEME/com.bbk.launcher2"
if [ "${'$'}(settings get global zeroxware_aosp_statusbar 2>/dev/null || true)" != "1" ]; then
  rm -f "${'$'}THEME/com.android.systemui"
fi
tar -xzf "${'$'}TEMPLATE" -C "${'$'}THEME" --exclude='./com.bbk.launcher2' --exclude='./com.android.systemui'
rm -rf "${'$'}NEW"
mkdir -p "${'$'}NEW"
for SOURCE in "${'$'}STAGE"/*.png; do
  [ -f "${'$'}SOURCE" ] || continue
  NAME=${'$'}{SOURCE##*/}
  cp "${'$'}SOURCE" "${'$'}NEW/${'$'}NAME"
done
[ -n "${'$'}(ls -A "${'$'}NEW")" ]
rm -rf "${'$'}ICONS"
restorecon -RF "${'$'}THEME" 2>/dev/null || true
settings put global theme_icons_style_explore 1
settings put global zeroxware_themed_launcher_icons 0
settings delete global zeroxware_live_icon_pack
settings delete global zeroxware_live_pack_recolor
settings delete global zeroxware_live_pack_background
settings delete global zeroxware_force_monet_icons
am force-stop com.bbk.launcher2
am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
sleep 2
settings put global theme_icons_style_explore 2
am force-stop com.bbk.launcher2
am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
sleep 2
settings put global theme_icons_style_explore 1
am force-stop com.bbk.launcher2
am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
sleep 2
mkdir -p "${'$'}ICONS"
for SOURCE in "${'$'}NEW"/*.png; do
  [ -f "${'$'}SOURCE" ] || continue
  cp "${'$'}SOURCE" "${'$'}ICONS/"
done
rm -rf "${'$'}NEW"
chown -R root:root "${'$'}ICONS"
chmod 777 "${'$'}ICONS"
chmod 777 "${'$'}ICONS"/*.png
restorecon -RF "${'$'}ICONS" 2>/dev/null || true
am force-stop com.bbk.launcher2
am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null
sleep 2
echo applied
""".trimIndent()

    private companion object {
        const val MARK_LAUNCHER_ICONS_DIRTY = Keys.MARK_LAUNCHER_ICONS_DIRTY
    }

}
