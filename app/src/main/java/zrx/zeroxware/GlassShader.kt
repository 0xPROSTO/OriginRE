package zrx.zeroxware

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.Instrumentation
import android.content.Context
import android.graphics.RuntimeShader
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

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

    /** 1 = the launcher's and SystemUI's glass is drawn by [BODY]; read when the process starts. */
    const val SETTING = "zeroxware_glass_apple"

    val PACKAGES = setOf(HookRouter.LAUNCHER, HookRouter.SYSTEMUI)

    /** What of vivo's GlassFilter is replaced: from its first line under `uNeedLiquidGlass` to its return. */
    private const val START = "float minSize = min(size.x, size.y);"
    private const val END = "return half4(col.rgb * sdf_alpha, srcCol.a * sdf_alpha);"
    private const val OLD_LENGTH = 8187
    private const val OLD_SHA = "7bbfa401e93d7342d16e313f1bf749670c71b8b43697cac6b6be865fa5114ee8"

    private var installed = false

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
        if (Settings.Global.getInt(app.contentResolver, SETTING, 0) != 1) {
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
        val fresh = texts.map { it to replaced(it) }
        if (fresh.isEmpty() || fresh.any { it.second == null }) {
            HookDiagnostics.event(TAG, "NOT_APPLIED", "vivo's shader is not the known one: ${texts.map { it.bytes.size }}")
            return
        }
        // The shortest text is only the function the others are made of; the rest are whole shaders.
        val whole = fresh.filter { String(it.second!!).contains("half4 main(") }
        if (whole.isEmpty()) {
            HookDiagnostics.event(TAG, "NOT_APPLIED", "no whole shader among ${texts.map { it.bytes.size }}")
            return
        }
        whole.forEach { RuntimeShader(String(it.second!!)) }
        val compiled = SystemClock.elapsedRealtimeNanos()
        fresh.forEach { (text, bytes) -> Memory.write(text.address, bytes!!) }
        val written = SystemClock.elapsedRealtimeNanos()
        // A failed write would show as a wrong read here and not as a broken shader later.
        val good = fresh.count { (text, bytes) -> Memory.read(text.address, bytes!!.size).contentEquals(bytes) }
        HookDiagnostics.applied(TAG, "$good of ${fresh.size} texts ${texts.map { it.bytes.size }}, whole ${whole.size}: " +
            "find ${(found - begun) / 1000} us, compile ${(compiled - found) / 1000} us, write ${(written - compiled) / 1000} us")
    }

    /** A shader text in memory. */
    private class Text(val address: Long, val bytes: ByteArray)

    /** [text] with [BODY] instead of vivo's, padded to the same length; null when vivo's is not the known one. */
    private fun replaced(text: Text): ByteArray? {
        val source = String(text.bytes, Charsets.ISO_8859_1)
        val from = source.indexOf(START)
        if (from < 0 || from + OLD_LENGTH > source.length) return null
        val old = text.bytes.copyOfRange(from, from + OLD_LENGTH)
        if (!source.startsWith(END, from + OLD_LENGTH - END.length)) return null
        val sha = MessageDigest.getInstance("SHA-256").digest(old).joinToString("") { "%02x".format(it) }
        if (sha != OLD_SHA) return null
        val body = BODY.toByteArray()
        if (body.size > OLD_LENGTH) return null
        return text.bytes.copyOf().also { bytes ->
            body.copyInto(bytes, from)
            bytes.fill(' '.code.toByte(), from + body.size, from + OLD_LENGTH)
        }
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
     * Uses only what vivo's function has at this point: `coord`, `sdf` (distance, then the outward
     * normal; inside is negative), `size`, `srcCol`, `sdf_alpha`, `lightNormal` and the uniforms.
     * ASCII only: the length in memory is counted in bytes.
     */
    private val BODY = """
            float k = clamp(uRefractionIntensity / 100.0, 0.0, 1.6);
            float W = min(uRefractionRange, min(size.x, size.y) * 0.5);
            float x = -sdf.x;
            if (x > max(max(W, uLight2StrokeWidth), uLight1StrokeWidth * 8.0)) { return srcCol; }
            float2 n = safeNormalize(sdf.yz);
            float4 col = srcCol;
            if (x < W && k > 0.0) {
                // The outer third shows one ring from 0.55 W inside; past 0.76 W nothing is bent.
                float t = x / W;
                float s = mix(0.55, t, smoothstep(0.30, 0.76, t)) + 0.09 * (1.0 - smoothstep(0.0, 0.14, t));
                float2 p = coord - max(s - t, 0.0) * W * k * n;
                // Red comes from deeper than blue, the same all the way round.
                float a = max(uDispersionIntensity, 0.07) * W * k * (1.0 - smoothstep(0.05, 0.45, t));
                if (a > 0.05) {
                    float4 g = uBackdropImage.eval(p);
                    float4 r1 = uBackdropImage.eval(p - n * a), r2 = uBackdropImage.eval(p - n * a * 0.5);
                    float4 b1 = uBackdropImage.eval(p + n * a), b2 = uBackdropImage.eval(p + n * a * 0.5);
                    col = float4((r1.r + r2.r) * 0.5, (r2.g + g.g * 2.0 + b2.g) * 0.25, (b1.b + b2.b) * 0.5, g.a);
                } else {
                    col = uBackdropImage.eval(p);
                }
            }
            if (uLight1Intensity > 0.0 && uLight1StrokeWidth > 0.0) {
                float u = x / (uLight1StrokeWidth / 4.0);
                float3 vib = saturation(col.rgb, uLight1Saturation);
                float lobe = 1.0;
                if (uLight1LengthL != -2.0 && uLight1LengthR != -2.0) {
                    float nl = dot(safeNormalize(lightNormal), float2(sin(uLight1Rad), -cos(uLight1Rad)));
                    float lit = nl < 0.0 ? uLight1LengthR : uLight1LengthL;
                    lobe = lit > 0.0 ? pow(abs(nl), 3.0) : 0.0;
                }
                float bead = smoothstep(0.0, 1.0, u) * exp(-max(u - 1.0, 0.0) * 0.55);
                float tail = 0.10 * exp(-u / 9.0);
                col.rgb = mix(col.rgb, vib, min(1.0, (bead + tail) * lobe));
                col.rgb += uLightColor.rgb * uLight1Intensity * (bead * 0.75 + tail) * lobe;
                // A dark contour just inside the outline where the light does not reach.
                col.rgb *= 1.0 - 0.22 * (1.0 - lobe) * exp(-u * 0.6);
            }
            if (x <= uLight2StrokeWidth) {
                float l2 = max(dot(safeNormalize(lightNormal), float2(sin(uLight2Rad), -cos(uLight2Rad))), 0.0);
                float b2 = 1.0 - x / max(uLight2StrokeWidth, 1.0);
                col.rgb += uLightColor.rgb * uLight2Intensity * b2 * b2 * l2 * l2;
            }
            col.rgb = clamp(col.rgb, float3(0.0), float3(1.0));
            """.trimIndent() + "\n" + END
}
