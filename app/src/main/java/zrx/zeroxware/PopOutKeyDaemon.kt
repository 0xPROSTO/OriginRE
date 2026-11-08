package zrx.zeroxware

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/**
 * Real press / release of the physical keys for the Pop Out bulges and the power-hold assistant.
 *
 * With a late-loaded framework system_server never runs the module, and SystemUI only learns of
 * a volume change or a finished power press. A root shell reading the key devices with getevent
 * sees both edges of every press (~30 ms) and relays them to SystemUI as the same broadcast the
 * system_server hook would send. Only devices reporting volume keys are opened (gpio/pmic keys),
 * never the touchscreen.
 */
object PopOutKeyDaemon {
    private const val TAG = "OriginPopOutDaemon"
    private const val PID_FILE = "/data/local/tmp/zeroxware_popout.pid"
    const val ACTION_ENSURE = "zrx.zeroxware.POP_OUT_ENSURE_DAEMON"

    fun ensure(context: Context) {
        val r = context.contentResolver
        val needed = listOf(PopOutButtonsHook.SETTING_ENABLED, PopOutButtonsHook.SETTING_POWER_ASSISTANT)
            .any { Settings.Global.getInt(r, it, 0) == 1 }
        val assistant = Settings.Global.getInt(r, PopOutButtonsHook.SETTING_POWER_ASSISTANT, 0) == 1
        root((if (assistant) HOLD_ON else HOLD_OFF) + if (needed) STOP + START else STOP)
    }

    /**
     * vivo's long press must win before the finger lifts, or the release counts as a short press
     * and turns the screen off right after the assistant opened. The user's previous duration is
     * kept and restored when the gesture is switched off.
     */
    private const val HOLD_SETTING = "power_button_long_press_duration_ms"
    private const val HOLD_PREV = "zeroxware_power_long_press_prev"
    private const val HOLD_SAVED = "zeroxware_power_long_press_saved"
    private val HOLD_ON = """
        if [ "$(settings get global $HOLD_SAVED)" != 1 ]; then
            settings put global $HOLD_PREV "$(settings get global $HOLD_SETTING)"; settings put global $HOLD_SAVED 1
        fi
        settings put global $HOLD_SETTING 450
    """
    private val HOLD_OFF = """
        if [ "$(settings get global $HOLD_SAVED)" = 1 ]; then
            prev=$(settings get global $HOLD_PREV)
            if [ "${'$'}prev" = null ]; then settings delete global $HOLD_SETTING; else settings put global $HOLD_SETTING "${'$'}prev"; fi
            settings delete global $HOLD_PREV; settings delete global $HOLD_SAVED
        fi
    """

    fun start() = root(STOP + START)

    fun stop() = root(STOP)

    private fun root(script: String) {
        Thread {
            runCatching {
                val process = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText().trim()
                val code = process.waitFor()
                if (code != 0 || output.isNotEmpty()) Log.i(TAG, "exit=$code $output")
            }.onFailure { Log.w(TAG, "root shell failed", it) }
        }.start()
    }

    private val STOP = """
        if [ -f $PID_FILE ]; then pg=$(cat $PID_FILE); kill -TERM -${'$'}pg 2>/dev/null || kill -TERM ${'$'}pg 2>/dev/null; rm -f $PID_FILE; fi
    """

    // One getevent per device (it opens a single path; without one it would read the touchscreen).
    // Key codes: 0x72 VOLUMEDOWN, 0x73 VOLUMEUP, 0x74 POWER -> PopOutButtonsHook keys 1, 0, 2.
    // 0x50000000 = FLAG_RECEIVER_FOREGROUND | FLAG_RECEIVER_REGISTERED_ONLY.
    private val START = """
        devs=""
        for d in /dev/input/event*; do getevent -pl ${'$'}d 2>/dev/null | grep -qE 'KEY_VOLUME(UP|DOWN)' && devs="${'$'}devs ${'$'}d"; done
        [ -n "${'$'}devs" ] || { echo "no key devices"; exit 1; }
        setsid sh -c '
            echo ${'$'}${'$'} > $PID_FILE
            for dev in '"${'$'}devs"'; do
                getevent -q ${'$'}dev | while read -r t c v; do
                    [ "${'$'}t" = 0001 ] || continue
                    case "${'$'}c" in 0073) k=0;; 0072) k=1;; 0074) k=2;; *) continue;; esac
                    case "${'$'}v" in 00000001) d=true;; 00000000) d=false;; *) continue;; esac
                    cmd activity broadcast -a ${PopOutButtonsHook.ACTION_KEY} -p com.android.systemui -f 0x50000000 --ei key ${'$'}k --ez down ${'$'}d >/dev/null 2>&1 &
                done &
            done
            wait
        ' </dev/null >/dev/null 2>&1 &
    """
}

/** SystemUI asks for the daemon on every start, so it survives SystemUI and app restarts. */
class PopOutDaemonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PopOutKeyDaemon.ACTION_ENSURE) PopOutKeyDaemon.ensure(context)
    }
}
