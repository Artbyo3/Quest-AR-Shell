package com.ol.questshell.hardware

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Size
import androidx.core.content.ContextCompat
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class PassthroughCameraManager(
    private val context: Context,
    private val bridge: BridgeClient
) {
    companion object {
        const val PERMISSION_HEADSET_CAMERA = "horizonos.permission.HEADSET_CAMERA"
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private val streaming = AtomicBoolean(false)
    private val lastFrameSentMs = AtomicLong(0L)
    @Volatile private var streamIntervalMs = 200L
    @Volatile private var streamQuality = 75

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, PERMISSION_HEADSET_CAMERA) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    fun listCameras(): JSONObject {
        val arr = JSONArray()
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
            val maxSize = sizes.maxByOrNull { it.width * it.height }
            arr.put(JSONObject().apply {
                put("id", id)
                put("facing", facing ?: -1)
                if (maxSize != null) {
                    put("maxWidth", maxSize.width)
                    put("maxHeight", maxSize.height)
                }
            })
        }
        return JSONObject().apply {
            put("permissionGranted", hasCameraPermission())
            put("cameras", arr)
        }
    }

    fun snapshot(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        if (!hasCameraPermission()) {
            onDone(Result.failure(SecurityException("Permission $PERMISSION_HEADSET_CAMERA not granted")))
            return
        }
        val camId = pickCameraId(params.optString("cameraId", ""))
            ?: run {
                onDone(Result.failure(IllegalStateException("No camera available")))
                return
            }
        val quality = params.optInt("quality", 80).coerceIn(20, 100)
        val includeBase64 = params.optBoolean("includeBase64", false)

        ensureThread()
        openSession(camId, quality, singleShot = true) { jpeg, w, h, err ->
            if (err != null) {
                onDone(Result.failure(err))
                return@openSession
            }
            if (jpeg != null) {
                bridge.sendBinary(ProtocolModels.STREAM_CAMERA_JPEG, jpeg)
                val res = JSONObject().apply {
                    put("cameraId", camId)
                    put("width", w)
                    put("height", h)
                    put("bytes", jpeg.size)
                    if (includeBase64) {
                        put("jpegBase64", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                    }
                }
                onDone(Result.success(res))
            }
        }
    }

    fun startStream(params: JSONObject, onDone: (Result<JSONObject>) -> Unit) {
        if (!hasCameraPermission()) {
            onDone(Result.failure(SecurityException("Permission $PERMISSION_HEADSET_CAMERA not granted")))
            return
        }
        val camId = pickCameraId(params.optString("cameraId", ""))
            ?: run {
                onDone(Result.failure(IllegalStateException("No camera available")))
                return
            }
        val fps = params.optInt("fps", 5).coerceIn(1, 30)
        streamIntervalMs = (1000L / fps)
        streamQuality = params.optInt("quality", 70).coerceIn(20, 100)
        streaming.set(true)

        ensureThread()
        openSession(camId, streamQuality, singleShot = false) { _, w, h, err ->
            if (err != null) {
                streaming.set(false)
                onDone(Result.failure(err))
            } else {
                onDone(Result.success(JSONObject().apply {
                    put("streaming", true)
                    put("cameraId", camId)
                    put("fps", fps)
                    put("width", w)
                    put("height", h)
                }))
            }
        }
    }

    fun stopStream(): JSONObject {
        streaming.set(false)
        closeCamera()
        return JSONObject().put("streaming", false)
    }

    private fun pickCameraId(requested: String): String? {
        val ids = cameraManager.cameraIdList
        if (ids.isEmpty()) return null
        if (requested.isNotBlank() && ids.contains(requested)) return requested
        return ids.first()
    }

    private fun ensureThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("QuestCameraBg").apply { start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSession(
        cameraId: String,
        quality: Int,
        singleShot: Boolean,
        callback: (jpeg: ByteArray?, width: Int, height: Int, err: Throwable?) -> Unit
    ) {
        closeCamera()
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: arrayOf(Size(640, 480))
        val targetSize = sizes.firstOrNull { it.width in 640..1280 } ?: sizes.first()

        val reader = ImageReader.newInstance(targetSize.width, targetSize.height, ImageFormat.YUV_420_888, 2)
        imageReader = reader
        val deliveredSingle = AtomicBoolean(false)

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (singleShot) {
                    if (deliveredSingle.compareAndSet(false, true)) {
                        val jpeg = yuvToJpeg(img, quality)
                        val w = img.width
                        val h = img.height
                        closeCamera()
                        callback(jpeg, w, h, null)
                    }
                } else if (streaming.get()) {
                    val now = System.currentTimeMillis()
                    if (now - lastFrameSentMs.get() >= streamIntervalMs) {
                        lastFrameSentMs.set(now)
                        val jpeg = yuvToJpeg(img, streamQuality)
                        bridge.sendBinary(ProtocolModels.STREAM_CAMERA_JPEG, jpeg)
                    }
                }
            } catch (e: Exception) {
                if (singleShot && deliveredSingle.compareAndSet(false, true)) {
                    closeCamera()
                    callback(null, 0, 0, e)
                }
            } finally {
                img.close()
            }
        }, bgHandler)

        val streamStartedNotified = AtomicBoolean(false)
        cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                cameraDevice = device
                try {
                    val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(reader.surface)
                    }
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            captureSession = session
                            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler)
                            if (!singleShot && streamStartedNotified.compareAndSet(false, true)) {
                                callback(null, targetSize.width, targetSize.height, null)
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            closeCamera()
                            callback(null, 0, 0, IllegalStateException("Camera session configuration failed"))
                        }
                    }, bgHandler)
                } catch (e: Exception) {
                    closeCamera()
                    callback(null, 0, 0, e)
                }
            }

            override fun onDisconnected(device: CameraDevice) {
                closeCamera()
            }

            override fun onError(device: CameraDevice, error: Int) {
                closeCamera()
                if (deliveredSingle.compareAndSet(false, true) || (!singleShot && streamStartedNotified.compareAndSet(false, true))) {
                    callback(null, 0, 0, IllegalStateException("Camera error code $error"))
                }
            }
        }, bgHandler)
    }

    private fun yuvToJpeg(image: Image, quality: Int): ByteArray {
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val nv21 = ByteArray(w * h * 3 / 2)
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var outPos = 0
        for (row in 0 until h) {
            yBuf.position(row * yRowStride)
            yBuf.get(nv21, outPos, w)
            outPos += w
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride
        val chromaHeight = h / 2
        val chromaWidth = w / 2
        for (row in 0 until chromaHeight) {
            for (col in 0 until chromaWidth) {
                val idx = row * uvRowStride + col * uvPixelStride
                nv21[outPos++] = vBuf.get(idx)
                nv21[outPos++] = uBuf.get(idx)
            }
        }

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }

    private fun closeCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    fun shutdown() {
        streaming.set(false)
        closeCamera()
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }
}
