package zrx.zeroxware

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/** The rear torch through Camera2: which camera has it, how many brightness levels it really has, switching it. */
internal class Torch(context: Context) {
    private val cameras = context.getSystemService(CameraManager::class.java)

    /** The back camera that has a flash unit, or null. */
    val id: String? = runCatching {
        cameras.cameraIdList.firstOrNull { camera ->
            val info = cameras.getCameraCharacteristics(camera)
            info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                info.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    }.getOrNull()

    /**
     * Brightness levels worth offering. The X300's HAL reports six, but only 1–4 are torch
     * currents (60, 111, 156, 195 mA per LED in the aw36515 kernel log): 5 stays at 195 mA and
     * 6 drops to 130 mA. vivo's own flashlight panel offers the same four gears
     * (`MoveGearLevel.GEAR_ONE`..`GEAR_MAX`) whenever `persist.vendor.camera.vivo_torch` is set,
     * so levels above that are dropped there.
     */
    val levels: Int = run {
        val camera = id ?: return@run 1
        val reported = runCatching {
            cameras.getCameraCharacteristics(camera).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL)
        }.getOrNull() ?: 1
        (if (vivoGears()) minOf(reported, VIVO_GEARS) else reported).coerceAtLeast(1)
    }

    /** The level the torch burns at now, or [fallback]. */
    fun level(fallback: Int): Int = id?.let { runCatching { cameras.getTorchStrengthLevel(it) }.getOrNull() } ?: fallback

    /** Turns the torch off, or on at [level] when it has levels. */
    fun set(on: Boolean, level: Int) {
        val camera = id ?: return
        when {
            !on -> cameras.setTorchMode(camera, false)
            levels > 1 -> cameras.turnOnTorchWithStrengthLevel(camera, level.coerceIn(1, levels))
            else -> cameras.setTorchMode(camera, true)
        }
    }

    fun listen(callback: CameraManager.TorchCallback, handler: android.os.Handler) = cameras.registerTorchCallback(callback, handler)

    fun stopListening(callback: CameraManager.TorchCallback) = cameras.unregisterTorchCallback(callback)

    private companion object {
        const val VIVO_GEARS = 4

        fun vivoGears(): Boolean = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
                .invoke(null, "persist.vendor.camera.vivo_torch", 0) as Int > 0
        }.getOrDefault(false)
    }
}
