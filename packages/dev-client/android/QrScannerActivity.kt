package dev.mpf.devclient

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.common.HybridBinarizer

/**
 * Minimal QR scanner for dev-server pairing (Camera2, no preview surface —
 * frames go straight to the decoder). Returns the decoded text in the
 * "qr_text" result extra; DevClientActivity parses host/port from it.
 */
class QrScannerActivity : Activity() {

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    @Volatile private var done = false
    private val qrReader = QRCodeReader()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val label = TextView(this)
        label.text = "Point the camera at an MPF dev-server QR code"
        label.setTextColor(Color.WHITE)
        label.setBackgroundColor(Color.BLACK)
        label.textSize = 20f
        label.gravity = Gravity.CENTER
        setContentView(label)
    }

    override fun onResume() {
        super.onResume()
        thread = HandlerThread("mpf-qr").also { it.start() }
        handler = Handler(thread!!.looper)
        openCamera()
    }

    override fun onPause() {
        closeCamera()
        thread?.quitSafely()
        thread = null
        handler = null
        super.onPause()
    }

    private fun openCamera() {
        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: return

            val imageReader = ImageReader.newInstance(1280, 720, ImageFormat.YUV_420_888, 2)
            reader = imageReader
            imageReader.setOnImageAvailableListener({ reader ->
                val image = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener
                try {
                    if (!done) decode(image.planes[0].buffer, image.width, image.height)
                } catch (_: Exception) {
                    // not a QR frame (yet) — keep scanning
                } finally {
                    image.close()
                }
            }, handler)

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    try {
                        val request = device.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW,
                        ).apply {
                            addTarget(imageReader.surface)
                        }.build()
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(
                            listOf(imageReader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    session = s
                                    try {
                                        s.setRepeatingRequest(request, null, handler)
                                    } catch (_: Exception) {
                                    }
                                }

                                override fun onConfigureFailed(s: CameraCaptureSession) {}
                            },
                            handler,
                        )
                    } catch (_: Exception) {
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                }
            }, handler)
        } catch (_: Exception) {
            finish()
        }
    }

    private fun decode(buffer: java.nio.ByteBuffer, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val data = ByteArray(buffer.remaining())
        buffer.get(data)
        val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val text = qrReader.decode(bitmap).text
        if (text.isNotBlank()) finishWith(text)
    }

    private fun finishWith(text: String) {
        if (done) return
        done = true
        runOnUiThread {
            val intent = Intent().putExtra("qr_text", text)
            setResult(RESULT_OK, intent)
            finish()
        }
    }

    private fun closeCamera() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        try {
            camera?.close()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        session = null
        camera = null
        reader = null
    }
}
