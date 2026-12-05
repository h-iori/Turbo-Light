package com.ioristudios.turbolight.lights

import android.os.IBinder
import android.os.Parcel
import android.util.Log
import kotlin.math.roundToInt

/**
 * Abstraction over the hardware ring LED binder so [LedStateCoordinator] can be unit tested.
 */
interface LedHardwareController {
    fun isServiceAvailable(): Boolean
    fun setCustomLight(
        colorArgb: Int,
        flashMode: Int,
        onMs: Int,
        offMs: Int,
        brightnessMode: Int = 0,
        packageName: String = DEFAULT_PACKAGE,
        styleType: Int = STYLE_CAMERA_RING,
        userId: Int = 0
    ): Result<Boolean>

    fun turnOff(): Result<Boolean>

    companion object {
        const val DEFAULT_PACKAGE = "com.android.camera"
        const val STYLE_CAMERA_RING = 12
    }
}

/**
 * Direct unprivileged Binder client for Xiaomi HyperOS `miui.lights.ILightsManager`
 * (transaction 4 = `setCustomLight`). Verified on Redmi Turbo 5 without root or Shizuku.
 */
object MiuiLightsBinder : LedHardwareController {
    private const val TAG = "MiuiLightsBinder"
    private const val SERVICE_NAME = "miui.lights.ILightsManager"
    private const val TRANSACTION_SET_CUSTOM_LIGHT = 4

    private fun getBinder(): IBinder? = runCatching {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        getService.invoke(null, SERVICE_NAME) as? IBinder
    }.getOrNull()

    override fun isServiceAvailable(): Boolean = getBinder() != null

    override fun setCustomLight(
        colorArgb: Int,
        flashMode: Int,
        onMs: Int,
        offMs: Int,
        brightnessMode: Int,
        packageName: String,
        styleType: Int,
        userId: Int
    ): Result<Boolean> {
        val binder = getBinder()
            ?: return Result.failure(IllegalStateException("$SERVICE_NAME binder is null"))

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SERVICE_NAME)
            data.writeInt(colorArgb)
            data.writeInt(flashMode)
            data.writeInt(onMs)
            data.writeInt(offMs)
            data.writeInt(brightnessMode)
            data.writeString(packageName)
            data.writeInt(styleType)
            data.writeInt(userId)

            val ok = binder.transact(TRANSACTION_SET_CUSTOM_LIGHT, data, reply, 0)
            reply.readException()
            Result.success(ok)
        } catch (t: Throwable) {
            Log.e(TAG, "setCustomLight failed", t)
            Result.failure(t)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun turnOff(): Result<Boolean> =
        setCustomLight(colorArgb = 0, flashMode = 0, onMs = 0, offMs = 0)

    /**
     * Scales the RGB channels of [colorArgb] for the AW21024 controller.
     * Because HyperOS already applies a ~8% server-side alpha (`0x14`), we map user brightness
     * [0.05..1.0] into [0.40..1.0] so low slider settings remain clearly visible above PWM cutoff.
     */
    fun scaleColorBrightness(colorArgb: Int, brightness: Float): Int {
        val safeBrightness = if (brightness.isNaN()) 0.8f else brightness
        val clamped = safeBrightness.coerceIn(0.05f, 1.0f)
        val effective = (0.35f + 0.65f * clamped).coerceIn(0.35f, 1.0f)
        val r = (((colorArgb ushr 16) and 0xFF) * effective).roundToInt().coerceIn(0, 255)
        val g = (((colorArgb ushr 8) and 0xFF) * effective).roundToInt().coerceIn(0, 255)
        val b = ((colorArgb and 0xFF) * effective).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
