package com.perch.cam.detection

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.Image
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.camera.core.impl.TagBundle
import androidx.camera.core.impl.utils.ExifData
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.perch.cam.camera.Brightening
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/** The real model on real pictures, through the same path as a camera frame. */
@RunWith(AndroidJUnit4::class)
class ObjectDetectorInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val detector = ObjectDetector(instrumentation.targetContext)
    private val frame = FramePicture()

    /** A 640x360 scene with [asset] on a grey wall, [size] pixels large at the given place. */
    private fun scene(asset: String?, left: Int, top: Int, size: Int, light: Float = 1f): Bitmap {
        val out = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.rgb(150, 150, 150))
            if (asset != null) {
                val b = instrumentation.context.assets.open(asset).use(BitmapFactory::decodeStream)
                drawBitmap(b, null, Rect(left, top, left + size, top + size * b.height / b.width), Paint(Paint.FILTER_BITMAP_FLAG))
            }
            drawColor(Color.argb(((1 - light) * 255).toInt(), 0, 0, 0))
        }
        return out
    }

    /** What a camera gives for an upright [scene] when its sensor is turned by [rotation]. */
    private fun camera(scene: Bitmap, rotation: Int): ImageProxy {
        val s = if (rotation == 0) scene else
            Bitmap.createBitmap(scene, 0, 0, scene.width, scene.height, Matrix().apply { postRotate(-rotation.toFloat()) }, true)
        val w = s.width; val h = s.height
        val px = IntArray(w * h).also { s.getPixels(it, 0, w, 0, 0, w, h) }
        val y = ByteArray(w * h); val u = ByteArray(w * h / 4); val v = ByteArray(w * h / 4)
        for (i in px.indices) {
            val r = Color.red(px[i]); val g = Color.green(px[i]); val b = Color.blue(px[i])
            y[i] = (0.299f * r + 0.587f * g + 0.114f * b).toInt().toByte()
            val row = i / w; val col = i % w
            if (row % 2 == 0 && col % 2 == 0) {
                val c = row / 2 * (w / 2) + col / 2
                u[c] = (128 - 0.169f * r - 0.331f * g + 0.5f * b).toInt().coerceIn(0, 255).toByte()
                v[c] = (128 + 0.5f * r - 0.419f * g - 0.081f * b).toInt().coerceIn(0, 255).toByte()
            }
        }
        return FakeImage(w, h, rotation, listOf(y to w, u to w / 2, v to w / 2))
    }

    private fun find(scene: Bitmap, rotation: Int = 0, brighten: Brightening? = null, region: Box = Box(0f, 0f, 1f, 16f / 9f)): List<DetectedObject> {
        frame.copyFrom(camera(scene, rotation), brighten)
        return detector.detect(frame.crop(region))
    }

    @Test
    fun findsAPersonWhateverWayTheCameraIsTurned() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val found = find(scene("person.jpg", 60, 20, 330), rotation)
            assertTrue("turned $rotation: $found", found.any { it.kind == ObjectKind.PERSON && it.box.contains(0.33f, 0.3f) })
        }
    }

    @Test
    fun findsASmallPersonWhenLookingClosely() {
        val s = scene("person.jpg", 480, 120, 110)
        val close = RegionPicker().next(Box(480 / 640f, 120 / 360f, 110 / 640f, 110 / 360f), null, 16f / 9f)
        val found = find(s, region = close)
        assertTrue("$close: $found, whole picture: ${find(s)}", found.any { it.kind == ObjectKind.PERSON })
    }

    @Test
    fun findsAPersonInTheDarkAfterBrightening() {
        val dark = scene("person.jpg", 60, 20, 330, light = 0.12f)
        val d = MotionDetector()
        d.processYPlane(camera(dark, 0))
        val brighten = Brightening.of(d.brightness.mean, d.brightness.dark, d.brightness.bright)
        assertNotNull(brighten)
        assertTrue(find(dark, brighten = brighten).any { it.kind == ObjectKind.PERSON })
    }

    @Test
    fun aCatIsAPetAndAnEmptyWallIsNothing() {
        val found = find(scene("cat.jpg", 60, 20, 400))
        assertTrue("$found", found.any { it.kind == ObjectKind.PET } && found.none { it.kind == ObjectKind.PERSON })
        assertEquals(emptyList<DetectedObject>(), find(scene(null, 0, 0, 0)))
    }

    @Test
    fun theSnapshotIsUprightAndHasTheRightColours() {
        val red = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 40, 40)) }
        frame.copyFrom(camera(red, 90), null)
        val shot = frame.snapshot()!!
        assertEquals(90, shot.rotationDegrees)
        val b = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size)
        val c = b.getPixel(b.width / 2, b.height / 2)
        assertTrue("got ${Integer.toHexString(c)}", Color.red(c) > 170 && Color.green(c) < 80 && Color.blue(c) < 80)
    }

    private class FakeImage(
        override val width: Int, override val height: Int, rotation: Int, data: List<Pair<ByteArray, Int>>
    ) : ImageProxy {
        private val planeArray: Array<ImageProxy.PlaneProxy> = data.map { (bytes, stride) ->
            object : ImageProxy.PlaneProxy {
                override val rowStride = stride
                override val pixelStride = 1
                override val buffer: ByteBuffer get() = ByteBuffer.wrap(bytes)
            } as ImageProxy.PlaneProxy
        }.toTypedArray()
        private val info = object : ImageInfo {
            override fun getTagBundle() = TagBundle.emptyBundle()
            override fun getTimestamp() = 0L
            override fun getRotationDegrees() = rotation
            override fun populateExifData(exifBuilder: ExifData.Builder) = Unit
        }
        override val format = android.graphics.ImageFormat.YUV_420_888
        override fun getImage(): Image? = null
        override fun getPlanes() = planeArray
        override fun getImageInfo(): ImageInfo = info
        override val cropRect = Rect(0, 0, width, height)
        override fun setCropRect(rect: Rect?) = Unit
        override fun close() = Unit
    }
}
