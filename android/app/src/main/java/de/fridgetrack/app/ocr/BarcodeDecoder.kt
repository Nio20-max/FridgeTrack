package de.fridgetrack.app.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer

/**
 * Pure-Apache-2.0 barcode decoding on CameraX ImageAnalysis frames using ZXing core.
 * Supports EAN-13, EAN-8, UPC-A, UPC-E, Code 128, QR Code, plus Code 39 / ITF as a bonus.
 *
 * YUV_420_888 frames are fed to ZXing's [PlanarYUVLuminanceSource] using only the Y
 * (luminance) plane: barcodes are monochrome patterns, so chroma conversion, NV21
 * repacking, JPEG compression and Bitmap allocation are all unnecessary (and were a
 * source of stride/pixelStride bugs and OOM on high-resolution frames).
 */
object BarcodeDecoder {
    private const val MAX_FRAME_PIXELS = 3_000_000
    private const val MAX_BITMAP_PIXELS = 4_000_000

    private val supportedFormats = listOf(
        BarcodeFormat.EAN_13,
        BarcodeFormat.EAN_8,
        BarcodeFormat.UPC_A,
        BarcodeFormat.UPC_E,
        BarcodeFormat.CODE_128,
        BarcodeFormat.QR_CODE,
        BarcodeFormat.CODE_39,
        BarcodeFormat.ITF
    )

    private val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to supportedFormats,
        DecodeHintType.TRY_HARDER to true
    )

    private val reader = MultiFormatReader().apply { setHints(hints) }

    /** Decodes a YUV_420_888 or JPEG CameraX frame; never throws, returns the raw value or null. */
    fun decode(imageProxy: ImageProxy): String? = try {
        decodeFrameUnsafe(imageProxy)
    } catch (_: NotFoundException) {
        null
    } catch (_: Throwable) {
        // Includes OutOfMemoryError and any Image/Runtime exceptions from the camera pipeline.
        // Caller (ScannenScreen) closes the ImageProxy in its finally block.
        null
    }

    /** Decodes a Bitmap with ZXing; never throws, returns the raw value or null. */
    @Synchronized
    fun decode(bitmap: Bitmap): String? {
        return try {
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0) return null
            if (width.toLong() * height > MAX_BITMAP_PIXELS) return null
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val source = RGBLuminanceSource(width, height, pixels)
            val binary = BinaryBitmap(HybridBinarizer(source))
            reader.decode(binary)?.text
        } catch (_: NotFoundException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    private fun decodeFrameUnsafe(imageProxy: ImageProxy): String? {
        val image = imageProxy.image ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        if (width.toLong() * height > MAX_FRAME_PIXELS) return null
        val rotation = ((imageProxy.imageInfo.rotationDegrees % 360) + 360) % 360

        return when (image.format) {
            ImageFormat.YUV_420_888 -> {
                val yPlane = image.planes.firstOrNull() ?: return null
                val yBuffer = yPlane.buffer.duplicate()
                // Validate stride/limit before touching the native-backed buffer.
                val rowStride = yPlane.rowStride
                // The last row needs only `width` valid bytes, no trailing stride padding.
                val minRequired = rowStride * (height - 1) + width
                if (rowStride < width || minRequired <= 0 || yBuffer.remaining() < minRequired) return null
                // Compact to a contiguous width*height luminance buffer (rowStride may exceed width).
                val yData = ByteArray(width * height)
                for (row in 0 until height) {
                    yBuffer.position(row * rowStride)
                    yBuffer.get(yData, row * width, width)
                }
                val rotated = rotateYPlane(yData, width, height, rotation)
                val outWidth = if (rotation == 90 || rotation == 270) height else width
                val outHeight = if (rotation == 90 || rotation == 270) width else height
                val source = PlanarYUVLuminanceSource(
                    rotated,
                    outWidth,
                    outHeight,
                    0,
                    0,
                    outWidth,
                    outHeight,
                    false
                )
                reader.decode(BinaryBitmap(HybridBinarizer(source)))?.text
            }
            ImageFormat.JPEG -> {
                val jpeg = readPlaneToByteArray(image.planes.firstOrNull() ?: return null)
                // Downscale large JPEGs to bound decode memory.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                val maxEdge = 2048
                val sampleSize = if (longest > maxEdge) {
                    maxOf(1, longest / maxEdge)
                } else 1
                val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
                val bitmap = if (rotation == 0) decoded else {
                    val matrix = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
                    val rotated = Bitmap.createBitmap(
                        decoded, 0, 0, decoded.width, decoded.height, matrix, true
                    )
                    if (rotated !== decoded) decoded.recycle()
                    rotated
                }
                try {
                    decode(bitmap)
                } finally {
                    bitmap.recycle()
                }
            }
            else -> null
        }
    }

    /**
     * Rotates a compacted Y (luminance) plane clockwise by [rotation] degrees (0/90/180/270),
     * returning a new contiguous buffer; dimensions swap for 90/270.
     */
    private fun rotateYPlane(
        src: ByteArray,
        width: Int,
        height: Int,
        rotation: Int
    ): ByteArray {
        if (rotation == 0) return src
        val outWidth = if (rotation == 90 || rotation == 270) height else width
        val outHeight = if (rotation == 90 || rotation == 270) width else height
        val dst = ByteArray(outWidth * outHeight)
        for (y in 0 until outHeight) {
            for (x in 0 until outWidth) {
                val srcX: Int
                val srcY: Int
                when (rotation) {
                    90 -> {
                        srcX = y
                        srcY = outWidth - 1 - x
                    }
                    180 -> {
                        srcX = width - 1 - x
                        srcY = height - 1 - y
                    }
                    270 -> {
                        srcX = outHeight - 1 - y
                        srcY = x
                    }
                    else -> {
                        srcX = x
                        srcY = y
                    }
                }
                dst[y * outWidth + x] = src[srcY * width + srcX]
            }
        }
        return dst
    }

    private fun readPlaneToByteArray(plane: android.media.Image.Plane): ByteArray {
        val buffer: ByteBuffer = plane.buffer.duplicate()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }
}
