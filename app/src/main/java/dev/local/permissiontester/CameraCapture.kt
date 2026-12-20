package dev.local.permissiontester

import android.Manifest.permission.CAMERA
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max

private const val MAX_CAPTURE_DIM_PX = 540
private const val PHOTO_CHUNK_RAW_BYTES = 4800

internal fun packPhotoPackets(
    jpegBytes: ByteArray,
    facing: String,
    keyBytes: ByteArray,
    encoder: (ByteArray) -> String,
    time: Long = System.currentTimeMillis(),
    photoId: String = UUID.randomUUID().toString()
): List<EncryptedPacket> {
    if (jpegBytes.isEmpty()) return emptyList()
    val chunks = mutableListOf<ByteArray>()
    var offset = 0
    while (offset < jpegBytes.size) {
        val end = minOf(jpegBytes.size, offset + PHOTO_CHUNK_RAW_BYTES)
        chunks += jpegBytes.copyOfRange(offset, end)
        offset = end
    }
    val total = chunks.size
    val safeId = jsonEscape(photoId)
    val safeFacing = jsonEscape(if (facing == "front") "front" else "back")
    return chunks.mapIndexed { index, slice ->
        val payload = """{"id":$safeId,"facing":$safeFacing,"t":$time,"index":$index,"total":$total,"data":"${encoder(slice)}"}"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        EncryptedPacket(
            iv = encoder(cipher.iv),
            data = encoder(cipher.doFinal(payload.toByteArray()))
        )
    }
}

internal sealed class CaptureResult {
    class Success(val bytes: ByteArray) : CaptureResult()
    class Failure(val reason: String) : CaptureResult()
}

internal fun packPhotoErrorPacket(
    facing: String,
    reason: String,
    keyBytes: ByteArray,
    encoder: (ByteArray) -> String,
    time: Long = System.currentTimeMillis(),
    photoId: String = UUID.randomUUID().toString()
): EncryptedPacket {
    val safeId = jsonEscape(photoId)
    val safeFacing = jsonEscape(if (facing == "front") "front" else "back")
    val safeReason = jsonEscape(reason.take(200))
    val payload = """{"id":$safeId,"facing":$safeFacing,"t":$time,"error":$safeReason}"""
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
    return EncryptedPacket(
        iv = encoder(cipher.iv),
        data = encoder(cipher.doFinal(payload.toByteArray()))
    )
}

internal object CameraCapture {
    private val captureMutex = Mutex()

    suspend fun captureJpeg(context: Context, facing: String): CaptureResult = captureMutex.withLock {
        captureJpegLocked(context, facing)
    }

    private suspend fun captureJpegLocked(context: Context, facing: String): CaptureResult {
        if (context.checkSelfPermission(CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return CaptureResult.Failure("Camera permission not granted on the phone.")
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return CaptureResult.Failure("Camera service unavailable.")
        val targetFacing = if (facing == "front") {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            }.getOrDefault(false)
        } ?: return CaptureResult.Failure("Requested $facing camera not found.")

        val chars = manager.getCameraCharacteristics(cameraId)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.sortedBy { it.width * it.height }
            .orEmpty()
        val chosen = sizes.firstOrNull { it.width >= 640 && it.height >= 480 }
            ?: sizes.lastOrNull()
            ?: return CaptureResult.Failure("No compatible JPEG output size.")

        val thread = HandlerThread("CamCapture").apply { start() }
        val handler = Handler(thread.looper)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        var previewSurface: Surface? = null
        var previewTexture: SurfaceTexture? = null

        return try {
            withTimeoutOrNull(12_000L) {
                var openedDevice: CameraDevice? = null
                var openError: String? = null
                for (attempt in 0 until 3) {
                    val opened = CompletableDeferred<Pair<CameraDevice?, String?>>()
                    try {
                        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                            override fun onOpened(camera: CameraDevice) {
                                opened.complete(camera to null)
                            }

                            override fun onDisconnected(camera: CameraDevice) {
                                camera.close()
                                opened.complete(null to "Camera disconnected.")
                            }

                            override fun onError(camera: CameraDevice, error: Int) {
                                camera.close()
                                val msg = when (error) {
                                    ERROR_CAMERA_IN_USE -> "Camera is currently in use by another app."
                                    ERROR_MAX_CAMERAS_IN_USE -> "Maximum cameras in use."
                                    ERROR_CAMERA_DISABLED -> "Camera disabled by device policy or background restriction."
                                    else -> "Camera error ($error)."
                                }
                                opened.complete(null to msg)
                            }
                        }, handler)
                        val result = opened.await()
                        openedDevice = result.first
                        openError = result.second
                        if (openedDevice != null) break
                    } catch (e: CameraAccessException) {
                        if (e.reason == CameraAccessException.CAMERA_IN_USE ||
                            e.reason == CameraAccessException.MAX_CAMERAS_IN_USE
                        ) {
                            if (attempt == 2) throw e
                            delay(if (attempt == 0) 600L else 1000L)
                            continue
                        }
                        throw e
                    }
                    if (attempt < 2 && openError?.contains("in use", ignoreCase = true) == true) {
                        delay(if (attempt == 0) 600L else 1000L)
                    } else {
                        break
                    }
                }
                if (openedDevice == null) {
                    return@withTimeoutOrNull CaptureResult.Failure(
                        if (openError?.contains("in use", ignoreCase = true) == true)
                            "Camera is currently in use by another app. Close it (or finish the call) and try again."
                        else openError ?: "Unable to open camera."
                    )
                }
                device = openedDevice
                val cam = openedDevice

                reader = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.JPEG, 2)
                val jpegDeferred = CompletableDeferred<ByteArray?>()
                reader!!.setOnImageAvailableListener({ ir ->
                    val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        jpegDeferred.complete(bytes)
                    } finally {
                        img.close()
                    }
                }, handler)

                previewTexture = SurfaceTexture(0).apply { setDefaultBufferSize(chosen.width, chosen.height) }
                previewSurface = Surface(previewTexture)

                val sessionDeferred = CompletableDeferred<CameraCaptureSession?>()
                @Suppress("DEPRECATION")
                cam.createCaptureSession(
                    listOf(previewSurface!!, reader!!.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            sessionDeferred.complete(s)
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            sessionDeferred.complete(null)
                        }
                    },
                    handler
                )

                session = sessionDeferred.await()
                    ?: return@withTimeoutOrNull CaptureResult.Failure("Camera session configuration failed.")
                val previewReq = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(previewSurface!!)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                }.build()
                session!!.setRepeatingRequest(previewReq, null, handler)
                delay(450L)

                val stillReq = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader!!.surface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                }.build()
                session!!.capture(stillReq, null, handler)

                val rawJpeg = jpegDeferred.await()
                    ?: return@withTimeoutOrNull CaptureResult.Failure("Camera returned no image.")
                val normalized = normalizeJpeg(
                    rawJpeg,
                    sensorOrientation,
                    targetFacing == CameraCharacteristics.LENS_FACING_FRONT
                ) ?: return@withTimeoutOrNull CaptureResult.Failure("Failed to process captured image.")
                CaptureResult.Success(normalized)
            } ?: CaptureResult.Failure("Camera capture timed out.")
        } catch (_: SecurityException) {
            CaptureResult.Failure("Android blocked camera access while the app is closed or backgrounded.")
        } catch (e: CameraAccessException) {
            val msg = when (e.reason) {
                CameraAccessException.CAMERA_IN_USE,
                CameraAccessException.MAX_CAMERAS_IN_USE ->
                    "Camera is currently in use by another app. Close it (or finish the call) and try again."
                CameraAccessException.CAMERA_DISABLED ->
                    "Camera disabled by device policy or background restriction."
                CameraAccessException.CAMERA_DISCONNECTED ->
                    "Camera disconnected. Please try again."
                else -> "Camera failed: ${e.message ?: e.javaClass.simpleName}"
            }
            CaptureResult.Failure(msg)
        } catch (e: Exception) {
            CaptureResult.Failure("Camera failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { previewSurface?.release() }
            runCatching { previewTexture?.release() }
            runCatching { thread.quitSafely() }
        }
    }

    private fun normalizeJpeg(raw: ByteArray, rotationDeg: Int, mirror: Boolean): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val maxDim = max(bounds.outWidth, bounds.outHeight)
        if (maxDim <= 0) return null
        var sample = 1
        while (maxDim / sample > MAX_CAPTURE_DIM_PX * 2) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            raw, 0, raw.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null

        val matrix = Matrix()
        if (rotationDeg != 0) matrix.postRotate(rotationDeg.toFloat())
        if (mirror) matrix.postScale(-1f, 1f)
        val currentMax = max(decoded.width, decoded.height).toFloat()
        if (currentMax > MAX_CAPTURE_DIM_PX) {
            val scale = MAX_CAPTURE_DIM_PX / currentMax
            matrix.postScale(scale, scale)
        }
        val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (transformed !== decoded) decoded.recycle()

        val out = ByteArrayOutputStream()
        transformed.compress(Bitmap.CompressFormat.JPEG, 52, out)
        transformed.recycle()
        return out.toByteArray()
    }
}
