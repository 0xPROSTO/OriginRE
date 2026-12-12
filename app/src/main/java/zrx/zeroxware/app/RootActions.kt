package zrx.zeroxware.app

import android.content.Context
import java.io.File
import zrx.zeroxware.core.HookRouter
import zrx.zeroxware.core.HookStatus
import zrx.zeroxware.icons.FluxIcons
import zrx.zeroxware.icons.IconLook
import zrx.zeroxware.icons.IconPackFilter
import zrx.zeroxware.icons.LiveIconPack
import zrx.zeroxware.icons.StagedIcons
import zrx.zeroxware.icons.ThemedIcons
import zrx.zeroxware.systemapps.AboutBannerHook
import zrx.zeroxware.systemapps.AboutSpecs

data class RootResult(val success: Boolean, val message: String)

/** Everything the app does as root: settings writes, icon themes, restarts, Settings' own files. */
class RootActions(private val context: Context) {
    fun check(): RootResult = su("id")

    /**
     * Puts the PNGs of [result] into vivo's theme folder as the launcher's icons. [pixelSearchTint]
     * is kept for the search bar of AOSP themed icons. The theme that is applied on the phone stays
     * as it is; only its icon folder is replaced.
     */
    fun apply(result: StagedIcons, pixelSearchTint: Int?): RootResult = runCatching {
        val dir = File(context.getExternalFilesDir(null), "root").apply { mkdirs() }
        val script = File(dir, "icons.sh").apply {
            writeText("$SETTLE\n$ICON_SCRIPT")
            setReadable(true, false)
        }
        su("sh '${script.absolutePath}' '${result.stage.absolutePath}' '${pixelSearchTint ?: "none"}'").let {
            if (NO_THEME in it.message) RootResult(false, t(
                "Сначала примените любую тему в приложении «Темы», затем повторите",
                "Apply any theme in vivo's Themes app first, then try again")) else it
        }
    }.getOrElse { RootResult(false, it.message ?: "Unable to stage the icons") }

    fun applyIconPack(packageName: String, autoRecolor: Boolean, replaceBackground: Boolean): RootResult {
        if (!IconPackFilter.isPackageName(packageName)) return RootResult(false, "Invalid icon pack package")
        if (runCatching { context.packageManager.getApplicationInfo(packageName, 0) }.isFailure) return RootResult(false, "Icon pack is not installed")
        return suRestarting(listOf(
            "settings put global ${LiveIconPack.SETTING_PACK} '$packageName'",
            packOptions(autoRecolor, replaceBackground),
            "settings put global ${FluxIcons.SETTING} 0",
            "settings put global zeroxware_themed_launcher_icons 0",
            "settings put system themed_icon_enabled 0",
            "settings put secure themed_icon_enabled 0",
            "settings put system key_system_color_change \$(date +%s)",
            DROP_PICTURES,
            RELAUNCH_FRESH,
        ).joinToString("\n"))
    }

    fun setLiveIconPackOptions(autoRecolor: Boolean, replaceBackground: Boolean): RootResult =
        suRestarting(packOptions(autoRecolor, replaceBackground) + "\n" + RELAUNCH_FRESH)

    private fun packOptions(autoRecolor: Boolean, replaceBackground: Boolean) =
        "settings put global ${LiveIconPack.SETTING_AUTO_RECOLOR} ${if (autoRecolor) 1 else 0}; " +
            "settings put global ${LiveIconPack.SETTING_REPLACE_BACKGROUND} ${if (replaceBackground) 1 else 0}"

    /**
     * Puts one of the live looks ([IconLook]) on the home screen in place of any other. Flux leaves
     * themed and glass icons set under it: notification icons on glass follow those.
     */
    fun useLook(look: String): RootResult = suRestarting(listOf(
        listOf(LiveIconPack.SETTING_PACK, LiveIconPack.SETTING_AUTO_RECOLOR, LiveIconPack.SETTING_REPLACE_BACKGROUND, "zeroxware_pixel_search_aosp_tint", "zeroxware_force_monet_icons")
            .joinToString("; ") { "settings delete global $it" },
        "settings put global ${FluxIcons.SETTING} ${if (look == IconLook.FLUX) 1 else 0}",
        when (look) {
            IconLook.THEMED -> "settings put global ${ThemedIcons.SETTING_THEMED_GLASS} 0; ${themed(true)}"
            IconLook.GLASS -> "settings put global ${ThemedIcons.SETTING_THEMED_GLASS} 1; " +
                "if [ \"\$(settings get global ${Keys.GLASS_KEEP_ICONS})\" != 1 ]; then ${themed(true)}; fi"
            IconLook.FLUX -> ""
            // vivo's own themed icons are left alone unless this app had turned them on.
            else -> "settings put global ${ThemedIcons.SETTING_THEMED_GLASS} 0; if [ \"\$(settings get global ${Keys.THEMED_ICONS})\" = 1 ]; then ${themed(false)}; fi"
        },
        DROP_PICTURES,
        "restorecon -RF /data/bbkcore/theme 2>/dev/null || true",
        RELAUNCH_FRESH,
    ).joinToString("\n"))

    /** Whether the AOSP pictures are in the theme folder; a theme applied since takes them away. Null without root. */
    fun hasPictures(): Boolean? = su("if [ -f /data/bbkcore/theme/icons/$PICTURES_MARK ]; then echo yes; else echo no; fi")
        .takeIf { it.success }?.message?.let { it == "yes" }

    /** Themed icons on or off, together with vivo's own switches for them. */
    fun themed(on: Boolean): String {
        val v = if (on) 1 else 0
        return "settings put global ${Keys.THEMED_ICONS} $v; settings put system themed_icon_enabled $v; settings put secure themed_icon_enabled $v; " +
            "settings put system key_icon_color_follow_system $v; settings put system key_system_color_change \$(date +%s)"
    }

    /** Writes a catalog setting; [extra] runs right after, before any restart the setting needs. */
    fun put(key: String, value: String, extra: String = ""): RootResult {
        if (!KEY.matches(key) || !Regex("-?[0-9A-Za-z_.]*").matches(value)) return RootResult(false, "Invalid setting")
        return su("settings put global $key '$value'; $extra")
    }

    /** Writes a comma-separated list (package names, Bluetooth addresses); an empty one is deleted. */
    fun putList(key: String, value: String): RootResult {
        if (!KEY.matches(key) || !Regex("[0-9A-Za-z_.,:]*").matches(value)) return RootResult(false, "Invalid setting")
        return su(if (value.isEmpty()) "settings delete global $key" else "settings put global $key '$value'")
    }

    fun restart(target: Restart): RootResult = suRestarting(when (target) {
        Restart.LAUNCHER -> RELAUNCH_FRESH
        Restart.SYSTEMUI -> RESTART_SYSTEMUI
    })

    /** The hooked processes' diagnostics, see [HookStatus.COMMAND]; other packages' data needs init's namespace. */
    fun hookLogs(): RootResult = su(HookStatus.COMMAND, initNamespace = true)

    /** Apps cannot see other processes in /proc: root names system_server's pid. */
    fun systemServerPid(): Int? = su("pidof system_server").takeIf { it.success }?.message?.trim()?.toIntOrNull()

    fun globalSettings(): RootResult = su("settings list global")

    /** Lines from [SettingsBackup.importCommand]. */
    fun importGlobal(command: String): RootResult = su(command)

    /** Copies the prepared About phone banner into Settings' own data and restarts Settings. */
    fun installAboutBanner(file: File, stamp: Long): RootResult {
        val target = AboutBannerHook.FILE
        val folder = File(target).parent
        val label = "u:object_r:system_app_data_file:s0"
        // Settings may never have made its files folder: create it as Settings' own.
        val makeFolder = "[ -d '$folder' ] || { mkdir -p '$folder' && chown 1000:1000 '$folder' && chmod 0771 '$folder' && chcon $label '$folder'; }"
        val copy = "cp '${file.absolutePath}' '$target' && chown 1000:1000 '$target' && chmod 0644 '$target' && chcon $label '$target'"
        return su("{ $makeFolder; } && $copy && settings put global ${Keys.ABOUT_BANNER} $stamp && am force-stop ${HookRouter.SETTINGS}", initNamespace = true)
    }

    /**
     * Writes hex-encoded About phone spec texts ([AboutSpecs]) and restarts Settings; an empty one is deleted.
     * Goes through init's namespace like the banner: plain `su -c` left the keys unwritten on an X300 Pro.
     * Each row runs on its own: a failed delete of an empty row must not stop the writes after it,
     * and a failed write is echoed into the result message.
     */
    fun setAboutSpecs(values: Map<String, String>): RootResult {
        if (values.any { (key, value) -> !KEY.matches(key) || !Regex("[0-9a-f]*").matches(value) }) return RootResult(false, "Invalid setting")
        val rows = values.map { (key, value) ->
            if (value.isEmpty()) "settings delete global $key >/dev/null 2>&1"
            else "settings put global $key $value || echo \"put $key failed: \$?\""
        }
        return su((rows + "am force-stop ${HookRouter.SETTINGS}").joinToString("\n"), initNamespace = true)
    }

    fun resetAboutBanner(): RootResult =
        su("rm -f '${AboutBannerHook.FILE}' && settings put global ${Keys.ABOUT_BANNER} 0 && am force-stop ${HookRouter.SETTINGS}", initNamespace = true)

    /** [su] for a [command] that restarts the launcher or SystemUI, with [SETTLE] defined for it. */
    private fun suRestarting(command: String): RootResult = su("$SETTLE\n$command")

    /**
     * Runs [command] through su. With [initNamespace] it runs in init's mount namespace: su started
     * from this app stays in the app's own, where data isolation hides other packages' folders
     * under /data/user_de. The command then goes in on stdin rather than as an argument.
     */
    private fun su(command: String, initNamespace: Boolean = false): RootResult = runCatching {
        val argv = if (initNamespace) listOf("su", "-c", "nsenter -t 1 -m sh") else listOf("su", "-c", command)
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { if (initNamespace) { it.write(command); it.newLine() } }
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        val code = process.waitFor()
        RootResult(code == 0, output.ifBlank { if (code == 0) "Done" else "Error code $code" })
    }.getOrElse { RootResult(false, it.message ?: "Unable to start su") }

    private companion object {
        val KEY = Regex("[a-z0-9_]+")
        /** What the icon script prints when no vivo theme is applied. */
        const val NO_THEME = "no applied theme"
        const val HOME = "am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null"

        /**
         * Shell function `settle`: goes home and waits, at most about 8 s, until the launcher is on
         * top and on screen and no other app is. The launcher and SystemUI are killed only after
         * it: an app going home is animated by the launcher in a transition SystemUI plays, and
         * killed then, either leaves the app's input sink shown over the whole screen, which then
         * takes no touches (03.12.2026: this app's restart killed SystemUI while the app went home).
         * A hidden app's sink is NOT_VISIBLE; lines of the last ANR's dump are stale and left out.
         * Right after a force-stop the old launcher's sink may still be listed: the top activity
         * tells the new one is up.
         */
        val SETTLE = """
            settle() {
              $HOME || true
              sleep 0.3
              n=0
              while [ ${'$'}n -lt 25 ]; do
                sinks=${'$'}(dumpsys input | sed '/time of last ANR/,${'$'}d' | grep ActivityRecordInputSink || true)
                top=${'$'}(dumpsys activity activities 2>/dev/null | grep topResumedActivity || true)
                if echo "${'$'}top" | grep -q ${HookRouter.LAUNCHER} && echo "${'$'}sinks" | grep ${HookRouter.LAUNCHER} | grep -qv NOT_VISIBLE &&
                  ! echo "${'$'}sinks" | grep -v ${HookRouter.LAUNCHER} | grep -qv NOT_VISIBLE; then
                  break
                fi
                sleep 0.2
                n=${'$'}((n + 1))
              done
              sleep 0.5
            }
        """.trimIndent()

        /** Restarts the launcher with its icon cache marked stale and waits for it to show; needs [SETTLE]. */
        const val RELAUNCH_FRESH = "settle\nam force-stop ${HookRouter.LAUNCHER}; ${Keys.MARK_LAUNCHER_ICONS_DIRTY}\nsettle"

        /** Restarts SystemUI and vivo's plugin for it; needs [SETTLE]. */
        const val RESTART_SYSTEMUI = "settle\nam force-stop com.vivo.systemuiplugin; killall com.android.systemui 2>/dev/null || true"

        /** Tells this app's pictures in vivo's theme folder from a theme's own, which stand aside meanwhile. */
        const val PICTURES_MARK = ".zeroxware"
        const val PICTURES_OLD = ".icons_zeroxware_old"

        /**
         * Takes the AOSP pictures out of the theme folder, the way [ICON_SCRIPT] puts them in; does
         * nothing without them. Needs [SETTLE].
         */
        val DROP_PICTURES = """
            theme=/data/bbkcore/theme
            if [ -f "${'$'}theme/icons/$PICTURES_MARK" ]; then
              rm -rf "${'$'}theme/icons"
              settle
              for style in 1 2 1; do
                settings put global theme_icons_style_explore "${'$'}style"
                am force-stop com.bbk.launcher2
                settle
                sleep 1.5
              done
              if [ -d "${'$'}theme/$PICTURES_OLD" ]; then mv "${'$'}theme/$PICTURES_OLD" "${'$'}theme/icons"; fi
            fi
        """.trimIndent()

        /**
         * $1 staged PNG folder, $2 search bar tint or "none". New icons are copied next to the
         * theme first, the old folder goes, the launcher is cycled through vivo's icon styles so
         * it forgets the theme's cached icons, then the new folder is put in place. Runs after
         * [SETTLE].
         */
        val ICON_SCRIPT = """
            set -eu
            staged="${'$'}1"
            tint="${'$'}2"
            theme=/data/bbkcore/theme
            target="${'$'}theme/icons"
            pending="${'$'}theme/.icons_zeroxware_new"
            relaunch() {
              am force-stop com.bbk.launcher2
              settle
              sleep 1.5
            }
            if [ ! -d "${'$'}staged" ]; then
              echo "staged icons missing"
              exit 1
            fi
            # The icon folder only counts inside an applied theme; the stock look has none.
            if [ ! -f "${'$'}theme/description.xml" ]; then
              echo "$NO_THEME"
              exit 2
            fi
            if [ "${'$'}tint" = none ]; then
              settings delete global zeroxware_pixel_search_aosp_tint
            else
              settings put global zeroxware_pixel_search_aosp_tint "${'$'}tint"
            fi
            # Per-app theme overrides would win over the icon folder.
            rm -f "${'$'}theme/com.bbk.launcher2"
            [ "${'$'}(settings get global zeroxware_aosp_statusbar 2>/dev/null || true)" = 1 ] || rm -f "${'$'}theme/com.android.systemui"
            rm -rf "${'$'}pending"
            mkdir -p "${'$'}pending"
            find "${'$'}staged" -maxdepth 1 -name '*.png' -type f -exec cp {} "${'$'}pending/" \;
            if [ -z "${'$'}(ls -A "${'$'}pending")" ]; then
              echo "no icons were staged"
              exit 1
            fi
            # A theme's own icons come back when this look is taken off. Builds before the mark left
            # their pictures unmarked, owned by root and open to all: those are not a theme's.
            if [ -d "${'$'}target" ] && [ ! -f "${'$'}target/$PICTURES_MARK" ] && [ "${'$'}(stat -c %u:%a "${'$'}target")" != 0:777 ]; then
              rm -rf "${'$'}theme/$PICTURES_OLD"
              mv "${'$'}target" "${'$'}theme/$PICTURES_OLD"
            fi
            rm -rf "${'$'}target"
            restorecon -RF "${'$'}theme" 2>/dev/null || true
            for key in zeroxware_themed_launcher_icons ${ThemedIcons.SETTING_THEMED_GLASS} ${FluxIcons.SETTING}; do
              settings put global "${'$'}key" 0
            done
            for key in zeroxware_live_icon_pack zeroxware_live_pack_recolor zeroxware_live_pack_background zeroxware_force_monet_icons; do
              settings delete global "${'$'}key"
            done
            settle
            for style in 1 2 1; do
              settings put global theme_icons_style_explore "${'$'}style"
              relaunch
            done
            mv "${'$'}pending" "${'$'}target"
            touch "${'$'}target/$PICTURES_MARK"
            chown -R root:root "${'$'}target"
            chmod 777 "${'$'}target"
            chmod 777 "${'$'}target"/*.png
            restorecon -RF "${'$'}target" 2>/dev/null || true
            relaunch
            echo applied
        """.trimIndent()
    }
}
