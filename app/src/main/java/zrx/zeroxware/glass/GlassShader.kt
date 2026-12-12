package zrx.zeroxware.glass

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.Instrumentation
import android.content.Context
import android.graphics.RuntimeShader
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt
import zrx.zeroxware.BuildConfig
import zrx.zeroxware.app.row
import zrx.zeroxware.app.text
import zrx.zeroxware.core.DiagnosticHook
import zrx.zeroxware.core.HookBridge
import zrx.zeroxware.core.HookDiagnostics
import zrx.zeroxware.core.HookRouter

/**
 * Own body of vivo's glass shader, with the optics of iOS 26: a soft ring instead of the mirrored
 * fold at the edge, colour fringes all the way round, a narrow edge light with a tail.
 *
 * libhwui keeps the SkSL of its glass in four global `std::string`s, built when the library loads
 * and compiled by Skia only when the first glass of the process is drawn. The process finds them
 * by their pointers in the library's data segment and writes its own function body over vivo's, in
 * its own memory: the file and every other process stay as they are, and a restart of the process
 * takes it all back.
 *
 * Nothing is written unless vivo's text is exactly the known one ([OLD_SHA]), the new one compiles,
 * and the process has not been crashing with it ([Guard]).
 */
internal object GlassShader {
    private const val TAG = "GlassShader"

    /** 1 = the launcher's and SystemUI's glass is drawn by [BODY] (iOS), 0 = vivo's (OriginOS); read when the process starts. */
    const val SETTING = "zeroxware_glass_apple"
    /** 1 = vivo's glass keeps its body but gets colour fringes all round its edge ([fringed]); read when the process starts. */
    const val SETTING_ORIGIN_FRINGE = "zeroxware_glass_origin_fringe"

    val PACKAGES = setOf(HookRouter.LAUNCHER, HookRouter.SYSTEMUI)

    /** What of vivo's GlassFilter is replaced: from its first line under `uNeedLiquidGlass` to its return. */
    private const val FUNCTION = "half4 GlassFilter(float2 coord, float3 sdf, float2 halfSize, float2 centers, float2 lightNormal, float anisotropyScale){"
    private const val START = "float minSize = min(size.x, size.y);"
    private const val END = "return half4(col.rgb * sdf_alpha, srcCol.a * sdf_alpha);"
    private const val OLD_LENGTH = 8187
    private const val OLD_SHA = "7bbfa401e93d7342d16e313f1bf749670c71b8b43697cac6b6be865fa5114ee8"

    private var installed = false
    /** The glass of this process is drawn by [BODY]; vivo's with fringes ([fringed]) leaves it false. */
    @Volatile var active = false
        private set

    fun install(processName: String?) {
        // SystemUI's and the launcher's helper processes draw no glass worth the trouble.
        if (installed || processName !in PACKAGES) return
        installed = true
        // The last moment before the first window: the settings can be read, nothing is compiled.
        HookBridge.hookAllMethods(Instrumentation::class.java, "callApplicationOnCreate", object : DiagnosticHook() {
            override fun beforeSafe(param: MethodHookParam) {
                val app = param.args.firstOrNull() as? Application ?: return
                if (app.packageName != processName) return
                runCatching { start(app) }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", it.toString(), it) }
            }
        })
    }

    private fun start(app: Application) {
        val guard = Guard(app)
        val apple = Settings.Global.getInt(app.contentResolver, SETTING, 0) == 1
        val fringes = !apple && Settings.Global.getInt(app.contentResolver, SETTING_ORIGIN_FRINGE, 0) == 1
        if (!apple && !fringes) {
            guard.forget()
            return
        }
        guard.refusal()?.let {
            HookDiagnostics.event(TAG, "NOT_APPLIED", it)
            return
        }
        // Before the first touch of memory: whatever goes wrong below counts.
        guard.arm()
        val begun = SystemClock.elapsedRealtimeNanos()
        val texts = find()
        val found = SystemClock.elapsedRealtimeNanos()
        // The shortest text is only the function the others were made of: nothing compiles it again.
        val whole = texts.filter { String(it.bytes, Charsets.ISO_8859_1).contains("half4 main(") }
        val fresh = whole.map { it to if (apple) replaced(it) else fringed(it) }
        if (fresh.isEmpty() || fresh.any { it.second == null }) {
            HookDiagnostics.event(TAG, "NOT_APPLIED", "vivo's shader is not the known one: ${texts.map { it.bytes.size }}")
            return
        }
        fresh.forEach { RuntimeShader(String(it.second!!, Charsets.ISO_8859_1)) }
        val compiled = SystemClock.elapsedRealtimeNanos()
        fresh.forEach { (text, bytes) -> Memory.write(text.address, bytes!!) }
        val written = SystemClock.elapsedRealtimeNanos()
        // A failed write would show as a wrong read here and not as a broken shader later.
        val good = fresh.count { (text, bytes) -> Memory.read(text.address, bytes!!.size).contentEquals(bytes) }
        active = apple && good > 0
        HookDiagnostics.applied(TAG, "${if (apple) "iOS" else "vivo with fringes"}: $good of ${fresh.size} texts ${whole.map { it.bytes.size }}: " +
            "find ${(found - begun) / 1000} us, compile ${(compiled - found) / 1000} us, write ${(written - compiled) / 1000} us")
    }

    private val setFringe by lazy { View::class.java.getDeclaredMethod("setGlassEffectDispersion", Float::class.java) }
    private val setLens by lazy { View::class.java.getDeclaredMethod("setGlassEffectDispersionSaturation", Float::class.java) }
    /** Views whose sliders were not all at 100 %: they need a call to get back there too. */
    private val tuned = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<View, Boolean>()))

    /**
     * Gives [view]'s glass the sliders, through vivo's dispersion setters (see [BODY]): they reach
     * the shader at the next frame. Only for glass drawn by this process; SurfaceFlinger has its own
     * shader, which would take the numbers for a real dispersion. In battery saver the glass keeps
     * its lens and tone but loses the fringes (seven samples a pixel along the edge) and the swell
     * under a finger.
     */
    fun tune(view: View, style: GlassStyleHook.Style) {
        if (!active) return
        val press = presses[view] ?: 0
        val folder = GlassStyleHook.vivoLook(view)
        val toneless = GlassStyleHook.toneless(view)
        val plain = style.fringe == 1f && style.liquid == 1f && style.refraction == 1f && style.backdropTone == 1f && press == 0 && !style.saver && !folder && !toneless
        if (plain && view !in tuned) return
        tuned += view
        // The finger's point only while held: at rest the fringes keep their full precision.
        val hot = if (press > 0 && !style.saver) spots[view] ?: 0 else 0
        runCatching {
            val fringe = if (style.saver || folder) 0f else style.fringe.coerceIn(0f, 7.9f)
            val tone = if (folder) FOLDER_TONE else if (toneless) 0 else (style.backdropTone * 100).roundToInt().coerceIn(0, 250)
            setFringe.invoke(view, hot * 2048f + 1f + fringe + 8f * tone)
            setLens.invoke(view, press * PRESS_UNIT + (style.liquid * 100).roundToInt().coerceIn(1, 511) * 2048f + (style.refraction * 100).roundToInt().coerceIn(0, 2047))
        }.onFailure { HookDiagnostics.event(TAG, "NOT_APPLIED", "tune", it) }
    }

    /** How hard each pressed glass is held, 0..[PRESS_STEPS], for [BODY]'s lens. */
    private val presses = Collections.synchronizedMap(WeakHashMap<View, Int>())

    /** [view]'s glass held at [amount] (0..1): the lens folds as under a finger on iOS. */
    fun press(view: View, amount: Float, style: GlassStyleHook.Style) {
        val level = (amount * PRESS_STEPS).roundToInt().coerceIn(0, PRESS_STEPS)
        if ((presses[view] ?: 0) == level) return
        if (level == 0) presses.remove(view) else presses[view] = level
        tune(view, style)
        view.invalidate()
    }

    /** Where the finger is on each held glass: 1 + column + 16 * row of a 16 x 16 grid over it. */
    private val spots = Collections.synchronizedMap(WeakHashMap<View, Int>())

    /** The finger at [x], [y] (the view's own pixels) on [view]'s glass. */
    fun spot(view: View, x: Float, y: Float, style: GlassStyleHook.Style) {
        if (view.width <= 0 || view.height <= 0) return
        val column = (x / view.width * 15f).roundToInt().coerceIn(0, 15)
        val row = (y / view.height * 15f).roundToInt().coerceIn(0, 15)
        val code = 1 + column + 16 * row
        if (spots.put(view, code) == code) return
        if ((presses[view] ?: 0) > 0) {
            tune(view, style)
            view.invalidate()
        }
    }

    private const val PRESS_STEPS = 15
    /** The press rides above the width in the lens uniform: 15 * 2^20 + 2048 * 200 + 200 < 2^24, still exact. */
    private const val PRESS_UNIT = 1048576f
    /** The tone code [BODY] takes for the glass of vivo's folder plates: past the tone slider's 250. */
    private const val FOLDER_TONE = 255

    /** A shader text in memory. */
    private class Text(val address: Long, val bytes: ByteArray)

    /** Where vivo's body starts in [source] ([text]'s, one char a byte), [OLD_LENGTH] long; null when it is not the known one. */
    private fun known(source: String, text: Text): Int? {
        val function = source.indexOf(FUNCTION)
        val from = source.indexOf(START, function)
        val to = from + OLD_LENGTH
        if (function < 0 || from < 0 || to > source.length || !source.startsWith(END, to - END.length)) return null
        val sha = MessageDigest.getInstance("SHA-256").digest(text.bytes.copyOfRange(from, to)).joinToString("") { "%02x".format(it) }
        return if (sha == OLD_SHA) from else null
    }

    /**
     * [text] as vivo has it, but for its dispersion ([FRINGES]): seven samples from red to violet
     * along the edge's normal, here for every glass of the process and all round its edge. vivo
     * scales them by x * y from the centre (nothing along the middle of each side, the colours
     * swapped from corner to corner) and draws them only where a view asks. Padded to the same
     * length; null when vivo's text is not the known one.
     */
    private fun fringed(text: Text): ByteArray? {
        val source = String(text.bytes, Charsets.ISO_8859_1)
        val from = known(source, text) ?: return null
        var body = source.substring(from, from + OLD_LENGTH)
        FRINGES.forEach { (old, new) ->
            val at = body.indexOf(old)
            if (at < 0 || body.indexOf(old, at + 1) >= 0) return null
            body = body.replace(old, new)
        }
        return (source.substring(0, from) + body + source.substring(from + OLD_LENGTH)).padEnd(source.length).toByteArray(Charsets.ISO_8859_1)
    }

    /**
     * vivo's dispersion made fringes: red from [ORIGIN_FRINGE] of the lens's own shift deeper in,
     * violet as far out, about what iOS shows ([BODY]'s at 100 %); one sample where nothing bends.
     */
    private const val ORIGIN_FRINGE = "0.2"
    private val FRINGES = listOf(
        "if (uDispersionIntensity <= 0.0) {" to "if (d == 0.0) {",
        "float dispScale = (centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y);" to "float dispScale = $ORIGIN_FRINGE;",
        "float2 dispersedCoord = d * nrm * dispScale * uDispersionIntensity;" to "float2 dispersedCoord = d * nrm * dispScale;",
        "float sat = uDispersionSaturation;" to "float sat = 1.0;"
    )

    /** [text] with [BODY] instead of vivo's, padded to the same length; null when vivo's is not the known one. */
    private fun replaced(text: Text): ByteArray? {
        // One char per byte: vivo's comments are not ASCII.
        val source = String(text.bytes, Charsets.ISO_8859_1)
        val function = source.indexOf(FUNCTION)
        val from = known(source, text) ?: return null
        val to = from + OLD_LENGTH
        val fusion = source.contains(MOVED_FUSION[1])
        var rest = source.substring(to)
        (if (fusion) MOVED_FUSION else MOVED).forEach { line ->
            val at = source.indexOf(line)
            if (at < to || source.indexOf(line, at + 1) >= 0) return null
            rest = rest.replace(line, "")
        }
        val fresh = source.substring(0, function) + (if (fusion) HEAD_FUSION else HEAD) + "\n" + source.substring(function, from) + BODY + rest
        if (fresh.length > source.length) return null
        return fresh.padEnd(source.length).toByteArray(Charsets.ISO_8859_1)
    }

    /** The glass shaders among libhwui's global strings. */
    private fun find(): List<Text> {
        val data = ArrayList<LongRange>()
        val maps = Maps(File("/proc/self/maps").readText(Charsets.ISO_8859_1))
        // .bss follows the library's own data as an anonymous mapping.
        maps.library("/libhwui.so\n", data)
        val texts = ArrayList<Text>()
        data.forEach { range ->
            val size = (range.last + 1 - range.first).toInt()
            if (size > MAX_DATA) return@forEach
            val words = ByteBuffer.wrap(Memory.read(range.first, size)).order(ByteOrder.nativeOrder()).asLongBuffer()
            for (i in 0 until words.limit() - 2) {
                // libc++'s long string: capacity with bit 0 set, size, pointer.
                val capacity = words[i]
                val length = words[i + 1]
                val pointer = words[i + 2]
                if (capacity and 1L == 0L || length < OLD_LENGTH || length > MAX_TEXT || capacity - 1 < length || capacity > 2 * MAX_TEXT) continue
                val address = pointer and TAG_MASK
                if (!maps.writable(address, address + length)) continue
                val bytes = Memory.read(pointer, length.toInt())
                if (String(bytes, Charsets.ISO_8859_1).contains(START)) texts += Text(pointer, bytes)
            }
        }
        return texts
    }

    /** `/proc/self/maps`; thousands of lines, so a line is only taken apart when it is asked for. */
    private class Maps(private val text: String) {
        private var at = 0

        private fun hex(): Long {
            var value = 0L
            while (at < text.length) {
                val c = text[at++]
                val digit = if (c in '0'..'9') c - '0' else if (c in 'a'..'f') c - 'a' + 10 else break
                value = value shl 4 or digit.toLong()
            }
            return value
        }

        /** The writable mappings of the file whose lines end with [suffix], and the .bss right after. */
        fun library(suffix: String, into: MutableList<LongRange>) {
            var hit = text.indexOf(suffix)
            var end = -1L
            while (hit >= 0) {
                at = text.lastIndexOf('\n', hit) + 1
                val from = hex()
                val to = hex()
                if (text.startsWith("rw-p", at)) into += from until to
                end = to
                at = hit + suffix.length
                hit = text.indexOf(suffix, at)
            }
            if (end < 0) return
            // `at` is at the line after the library's last one.
            val from = hex()
            val to = hex()
            if (from == end && text.startsWith("rw-p", at)) into += from until to
        }

        /** Whether [from] until [to] lies in one private writable mapping. */
        fun writable(from: Long, to: Long): Boolean {
            at = 0
            while (at < text.length) {
                val start = hex()
                if (start > from) return false
                val end = hex()
                if (from < end) return to <= end && text.startsWith("rw-p", at)
                at = text.indexOf('\n', at) + 1
                if (at == 0) return false
            }
            return false
        }
    }

    private const val MAX_DATA = 4 shl 20
    private const val MAX_TEXT = 1L shl 20
    /** Heap pointers carry a tag in their top byte. */
    private const val TAG_MASK = 0x00FFFFFFFFFFFFFFL

    /**
     * Reads and writes of this process's own memory through ART's Unsafe, a word at a time. Its bulk
     * copies (copyMemoryToPrimitiveArray) check their bounds with a native abort: not worth it here.
     */
    private object Memory {
        private val type = Class.forName("sun.misc.Unsafe")
        private val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        private val getLong = type.getMethod("getLong", Long::class.java)
        private val putLong = type.getMethod("putLong", Long::class.java, Long::class.java)
        private val getByte = type.getMethod("getByte", Long::class.java)
        private val putByte = type.getMethod("putByte", Long::class.java, Byte::class.java)

        fun read(address: Long, size: Int): ByteArray {
            val buffer = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())
            var at = 0
            while (at + 8 <= size) { buffer.putLong(at, getLong.invoke(unsafe, address + at) as Long); at += 8 }
            while (at < size) { buffer.put(at, getByte.invoke(unsafe, address + at) as Byte); at++ }
            return buffer.array()
        }

        fun write(address: Long, bytes: ByteArray) {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
            var at = 0
            while (at + 8 <= bytes.size) { putLong.invoke(unsafe, address + at, buffer.getLong(at)); at += 8 }
            while (at < bytes.size) { putByte.invoke(unsafe, address + at, bytes[at]); at++ }
        }
    }

    /**
     * Keeps the shader out of a process that keeps crashing with it. The file holds the pid and the
     * start of the last process that had it, and how many of them crashed in a row; a switch turned
     * off and on, or another version of the module, starts the count again.
     */
    private class Guard(private val context: Context) {
        private val file = File(context.filesDir, "zeroxware-glass-shader")
        private var crashes = 0

        /** Why the shader must not be used now, or null. */
        fun refusal(): String? {
            val last = runCatching { file.readText().split(' ').map { it.toLong() } }.getOrNull()?.takeIf { it.size == 4 } ?: return null
            val (version, pid, since, count) = last
            if (version != BuildConfig.VERSION_CODE.toLong()) return null
            crashes = count.toInt()
            if (pid != 0L && crashed(pid.toInt(), since)) crashes++
            else if (pid != 0L && System.currentTimeMillis() - since > SETTLED_MS) crashes = 0
            if (crashes < MAX_CRASHES) return null
            // Remembered without a pid: the next start does not count the same crash again.
            save(0, since)
            return "$crashes crashes with the shader, switched off until it is turned off and on"
        }

        /** To be called before the process's memory is touched. */
        fun arm() = save(Process.myPid(), System.currentTimeMillis())

        fun forget() { if (file.exists()) file.delete() }

        private fun save(pid: Int, since: Long) = file.writeText("${BuildConfig.VERSION_CODE} $pid $since $crashes")

        /** A native crash is the shader's whenever it comes; a Java crash, an ANR or an end nobody noted only right after the start. */
        private fun crashed(pid: Int, since: Long): Boolean {
            val exit = runCatching {
                context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, pid, 1).firstOrNull()
            }.getOrNull() ?: return System.currentTimeMillis() - since < EARLY_MS
            return when (exit.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> true
                ApplicationExitInfo.REASON_SIGNALED -> exit.status in SHADER_SIGNALS
                ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE ->
                    exit.timestamp - since < EARLY_MS
                else -> false
            }
        }

        private companion object {
            const val MAX_CRASHES = 2
            const val SETTLED_MS = 10 * 60_000L
            const val EARLY_MS = 60_000L
            /** SIGILL, SIGABRT, SIGBUS, SIGSEGV. */
            val SHADER_SIGNALS = setOf(4, 6, 7, 11)
        }
    }

    /**
     * The helpers put before vivo's function in the plain and the glowing glass: the corner the
     * point belongs to (radius, exponent), the real normal, and the tone.
     *
     * The tone is iOS's shell glass (home screen, dock, control centre), measured on the user's
     * own pictures right inside the edge against the backdrop right outside it: over a dark
     * backdrop it lifts it by about 25 of 255 (13 becomes 37, 80 becomes 103), over a light one it
     * takes off 20 to 40 (198 becomes 160, 210 becomes 191), one rule for every size. Under Like
     * Apple the launcher's glass all wears the light masks of its big folders ([GlassStyleHook]),
     * which already lift a dark backdrop by about 20, so the pull goes to 0.27 at 0.26: on the
     * phone 30 becomes about 55 and 200 about 168. Build 490 pulled to 0.58 at 0.35, after the
     * user's pastel pictures (81 became 143): over dark trees 30 became 85, and the user found
     * icons, folders and the dock white (build 491).
     * Half of the pull follows the pixel, half the element's mean [m] (two points across it), so
     * detail stays and the whole element moves together.
     */
    private val HEAD = """
        uniform int uIsG2Style;
        uniform float4 uCornerRadius;
        uniform float4 uRadiusCurvature;
        float2 zrxCorner(float2 c) {
            if (c.x < 0.0) { return c.y < 0.0 ? float2(uCornerRadius.x, uRadiusCurvature.x) : float2(uCornerRadius.w, uRadiusCurvature.w); }
            return c.y < 0.0 ? float2(uCornerRadius.y, uRadiusCurvature.y) : float2(uCornerRadius.z, uRadiusCurvature.z);
        }
        float2 zrxNormal(float2 c, float2 halfSize, float2 n) {
            return gradSdRoundedRect(c, halfSize, uCornerRadius, uRadiusCurvature, uIsG2Style);
        }
        float3 zrxTone(float3 c, float m, float amount) {
            float y = dot(c, float3(0.2126, 0.7152, 0.0722));
            float lift = (0.27 - mix(y, m, 0.5)) * 0.26 * amount;
            return clamp(y + lift + (c - y) * (1.0 + 0.15 * amount), 0.0, 1.0);
        }
        """.trimIndent()

    /** The same for shapes that melt together: their common outline has only the normal it came with. */
    private val HEAD_FUSION = """
        uniform int uIsG2Style;
        uniform float uCornerRadius[3];
        uniform float uRadiusCurvature[3];
        float2 zrxCorner(float2 c) { return float2(uCornerRadius[0], uRadiusCurvature[0]); }
        float2 zrxNormal(float2 c, float2 halfSize, float2 n) { return n; }
        float3 zrxTone(float3 c, float m, float amount) {
            float y = dot(c, float3(0.2126, 0.7152, 0.0722));
            float lift = (0.27 - mix(y, m, 0.5)) * 0.26 * amount;
            return clamp(y + lift + (c - y) * (1.0 + 0.15 * amount), 0.0, 1.0);
        }
        """.trimIndent()

    /** What [HEAD] and [HEAD_FUSION] declare moves up from vivo's main. */
    private val MOVED = listOf("uniform int uIsG2Style;", "uniform float4 uCornerRadius;", "uniform float4 uRadiusCurvature;")
    private val MOVED_FUSION = listOf("uniform int uIsG2Style;", "uniform float uCornerRadius[kMaxShapes];", "uniform float uRadiusCurvature[kMaxShapes];")

    /**
     * Uses only what vivo's function has at this point: `coord`, `sdf` (distance on the screen, then
     * the outward normal; inside is negative), `size`, `srcCol`, `sdf_alpha`, `lightNormal`, the uniforms.
     * ASCII only: the length in memory is counted in bytes.
     *
     * The two dispersion uniforms carry the sliders ([tune]): `uDispersionIntensity` is 2048 *
     * the finger's point ([spot], only while held) + 1 + the fringes' strength + 8 * the tone's
     * percent, `uDispersionSaturation` is 2^20 * press (0..15, [press]) + 2048 * width + strength
     * of the lens, percents.
     * Vivo's own values (0 and 1) stand for all sliders at 100 %. A tone of 255 % ([FOLDER_TONE])
     * asks for the glass of vivo's folder plates instead: its own lens (the backdrop taken up to the
     * full refraction strength inwards at the edge, on a circle over the refraction range), its own
     * edge light, no fringes, no tone; the finger's swell stays.
     */
    private val BODY = """
            float zFringe = 1.0, zTone = 1.0, zHot = 0.0;
            if (uDispersionIntensity >= 1.0) {
                zHot = floor(uDispersionIntensity / 2048.0);
                float zCode = uDispersionIntensity - zHot * 2048.0;
                zTone = floor((zCode - 1.0) / 8.0);
                zFringe = zCode - 1.0 - zTone * 8.0;
                zTone = zTone / 100.0;
            }
            bool zVivo = zTone > 2.5;
            if (zVivo) { zTone = 0.0; zFringe = 0.0; }
            float zWide = 1.0, zLens = 1.0, zPress = 0.0;
            if (uDispersionSaturation >= 2048.0) {
                zPress = floor(uDispersionSaturation / 1048576.0);
                float zRest = uDispersionSaturation - zPress * 1048576.0;
                zWide = floor(zRest / 2048.0);
                zLens = (zRest - zWide * 2048.0) / 100.0;
                zWide = zWide / 100.0;
                zPress = zPress / 15.0;
            }
            // The lens is 0.6 of the corner radius wide; a superellipse counts as the circle that
            // cuts its corner as deep. Vivo fades the glass in and out through its intensity.
            float2 local = coord - centers;
            float zMin = min(halfSize.x, halfSize.y);
            float2 corner = zrxCorner(local);
            float R = min(corner.x, zMin);
            if (uIsG2Style == 1) { R *= mix(1.0, (1.0 - exp2(-1.0 / max(corner.y, 2.0))) / 0.2929, 0.35); }
            float capsule = smoothstep(0.7, 0.98, R / zMin);
            float zMean = 0.0;
            if (zTone > 0.0) {
                // Around each point, not the element: moved over a still backdrop it keeps its tone.
                float2 r = float2(min(0.5 * zMin, 120.0), 0.0);
                float4 m = uBackdropImage.eval(coord + r) + uBackdropImage.eval(coord - r) + uBackdropImage.eval(coord + r.yx) + uBackdropImage.eval(coord - r.yx);
                zMean = dot(m.rgb / max(m.a, 0.01), float3(0.2126, 0.7152, 0.0722));
            }
            float W = min(0.6 * max(R, 0.16 * zMin) * zWide, 0.9 * zMin);
            float k = clamp(uRefractionIntensity / 50.0, 0.0, 1.0) * 1.25 * zLens * mix(0.85, 1.1, smoothstep(50.0, 260.0, zMin)) * (1.0 + 0.5 * zPress);
            float x = -sdf.x;
            float wide = W * anisotropyScale;
            if (zVivo) { wide = max(min(uRefractionRange, zMin), 0.001); }
            // A held finger: the glass swells towards it like a drop and lights up a little from
            // inside, strongest under the finger and gone a glass-width away.
            float2 zShift = float2(0.0);
            float zGlow = 0.0;
            if (zPress > 0.0 && zHot > 0.0) {
                float2 cell = float2(mod(zHot - 1.0, 16.0), floor((zHot - 1.0) / 16.0)) / 15.0;
                float2 to = (cell * 2.0 - 1.0) * halfSize - local;
                float r = length(to) / max(zMin, 1.0);
                float drop = zPress * exp(-r * r * 1.5);
                zShift = to * 0.12 * drop;
                zGlow = 0.07 * drop;
                if (drop > 0.004) { srcCol = uBackdropImage.eval(coord + zShift); }
            }
            if (x > max(max(wide, uLight2StrokeWidth), uLight1StrokeWidth * 8.0)) {
                if (zGlow > 0.0) {
                    float3 e = zTone > 0.0 ? zrxTone(srcCol.rgb, zMean, zTone) : srcCol.rgb;
                    return half4(mix(e, float3(1.0), zGlow), srcCol.a);
                }
                return zTone > 0.0 ? half4(zrxTone(srcCol.rgb, zMean, zTone), srcCol.a) : srcCol;
            }
            float2 n = zrxNormal(local, halfSize, safeNormalize(sdf.yz));
            float4 col = srcCol;
            if (zVivo) {
                if (x < wide) { col = uBackdropImage.eval(coord + zShift - circleMap(min(1.0 - x / wide, 1.0)) *uRefractionIntensity / anisotropyScale * safeNormalize(sdf.yz) * smoothstep(0.0, 1.0, length(sdf.yz))); }
            } else if (x < wide && k > 0.0) {
                // The outer quarter shows one ring from 0.64 W inside, past 0.9 W nothing is bent. A
                // second, thin lens at the very edge shows what is deeper again, as a mirror does.
                float t = x / wide;
                float s = mix(0.64, t, smoothstep(0.24, 0.90, t)) + 0.32 * pow(1.0 - min(t / 0.30, 1.0), 2.0);
                // Held by a finger the ring becomes the full fold, deep at the edge and wide.
                s = mix(s, max(s, 1.0 - 0.35 * t), zPress);
                // Corners and capsules bend in full, a card's straight sides less.
                float bend = mix(mix(0.8, 1.0, capsule), 1.0, smoothstep(0.0, 0.7, 2.0 * abs(n.x * n.y)));
                float d = max(s - t, 0.0) * W * k * bend;
                float2 p = coord + zShift - d * n;
                // Red comes from deeper than blue, the same all the way round, and only in the bent part.
                float a = 0.13 * zFringe * W * min(k, 1.5) * mix(0.6, 1.0, bend) * (1.0 - smoothstep(0.10, 0.7, t));
                if (a > 0.1) {
                    float3 sum = float3(0.0);
                    float alpha = 0.0;
                    for (int i = -3; i <= 3; i++) {
                        float o = float(i) / 3.0;
                        float4 c = uBackdropImage.eval(p - n * a * o);
                        sum += c.rgb * clamp(1.0 - abs(float3(o) - float3(0.6667, 0.0, -0.6667)) * 1.5, 0.0, 1.0);
                        alpha += c.a;
                    }
                    col = float4(sum * 0.5, alpha / 7.0);
                } else {
                    col = uBackdropImage.eval(p);
                }
            }
            if (zTone > 0.0) { col.rgb = zrxTone(col.rgb, zMean, zTone); }
            col.rgb = mix(col.rgb, float3(1.0), zGlow);
            if (zVivo) {
                // Vivo's edge light, as its batch draws it on the folder plates. Like the lens it
                // counts from the edge as vivo moved it before this body (sdf.x - 1), no second shift.
                float e = abs(x);
                float g = max(halfSize.x, halfSize.y) * 2.8284;
                float2 ln = safeNormalize(lightNormal);
                if (e <= uLight1StrokeWidth) {
                    float t = lerp(uLight1StrokeWidth, 0.0, e);
                    t *= t;
                    if (uLight1LengthL != -2.0 && uLight1LengthR != -2.0) {
                        float a = max(dot(ln, normalize(calcLightPosition(centers, g * (0.5 + 0.5 * uLight1LengthL), uLight1Rad) - coord)), 0.0)
                            + max(dot(ln, normalize(calcLightPosition(centers, g * (0.5 + 0.5 * uLight1LengthR), uLight1Rad + PI) - coord)), 0.0);
                        t *= a * a;
                    }
                    col = mix(col, float4(saturation(col.rgb, uLight1Saturation), 1.0) + uLightColor * uLight1Intensity, t);
                }
                if (e <= uLight2StrokeWidth) {
                    float t = lerp(uLight2StrokeWidth, 0.0, e);
                    float a = max(dot(ln, normalize(calcLightPosition(centers, g * (0.5 + 0.5 * uLight2Length), uLight2Rad) - coord)), 0.0);
                    col = mix(col, float4(saturation(col.rgb, uLight1Saturation), 2.0) + uLightColor * uLight2Intensity, t * t * a * a);
                }
            }
            if (!zVivo && uLight1Intensity > 0.0 && uLight1StrokeWidth > 0.0) {
                // A line on the very edge, about two pixels wide and gone by the fourth.
                float d = max(x - 1.0, 0.0) / (0.26 * uLight1StrokeWidth);
                float b = exp(-d * d);
                float lit = 0.55;
                if (uLight1LengthL != -2.0 && uLight1LengthR != -2.0) {
                    // Lit where the edge faces the light (from above, a little from the left) and,
                    // weaker, where it faces away; the sides keep only a hairline.
                    float c = dot(safeNormalize(lightNormal), float2(sin(uLight1Rad - 0.2), -cos(uLight1Rad - 0.2)));
                    float side = c > 0.0 ? (uLight1LengthL > 0.0 ? 1.0 : 0.0) : (uLight1LengthR > 0.0 ? 0.6 : 0.0);
                    lit = uLight1LengthL > 0.0 || uLight1LengthR > 0.0 ? 0.06 + 0.94 * side * pow(abs(c), 1.5) : 0.0;
                }
                float power = uLight1Intensity * 1.3;
                // Vivo's own care for an HDR screen: a bright backdrop needs less light on it.
                if (uHdrSdrRatio > 1.0 && uLight1Intensity != 0.24 && uLight1Intensity != 0.48) {
                    power *= mix(1.0, 0.15 / uHdrSdrRatio, smoothstep(0.0, 0.5, dot(col.rgb, float3(0.299, 0.587, 0.114))));
                }
                // White mixed in, as on iOS: much over a dark backdrop, little over a light one.
                col.rgb = mix(col.rgb, uLightColor.rgb, clamp(power * lit * b, 0.0, 1.0));
            }
            if (!zVivo && x <= uLight2StrokeWidth) {
                float l2 = max(dot(safeNormalize(lightNormal), float2(sin(uLight2Rad), -cos(uLight2Rad))), 0.0);
                float b2 = 1.0 - x / max(uLight2StrokeWidth, 1.0);
                col.rgb += uLightColor.rgb * uLight2Intensity * b2 * b2 * l2 * l2;
            }
            col.rgb = clamp(col.rgb, float3(0.0), float3(1.0));
            """.trimIndent() + "\n" + END
}
