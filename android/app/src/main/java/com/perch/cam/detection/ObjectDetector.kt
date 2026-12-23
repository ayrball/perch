package com.perch.cam.detection

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector as MediaPipeDetector

/**
 * Finds people, pets and vehicles with EfficientDet-Lite0, on the phone itself: no picture leaves
 * it. Call from one thread only.
 */
class ObjectDetector(context: Context) : AutoCloseable {
    private val detector: MediaPipeDetector = MediaPipeDetector.createFromOptions(
        context,
        MediaPipeDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
            .setRunningMode(RunningMode.IMAGE)
            .setMaxResults(10)
            .setScoreThreshold(MIN_SCORE)
            .build()
    )

    /** Boxes are fractions of [picture]. */
    fun detect(picture: Bitmap): List<DetectedObject> {
        // Not closed: that would recycle [picture], which is used again for the next frame.
        val result = detector.detect(BitmapImageBuilder(picture).build())
        return result.detections().mapNotNull { d ->
            val category = d.categories().maxByOrNull { it.score() } ?: return@mapNotNull null
            val kind = ObjectKind.of(category.categoryName()) ?: return@mapNotNull null
            if (kind != ObjectKind.PERSON && category.score() < MIN_OTHER_SCORE) return@mapNotNull null
            val b = d.boundingBox()
            DetectedObject(
                kind,
                Box(b.left / picture.width, b.top / picture.height, b.width() / picture.width, b.height() / picture.height).clipped(),
                category.score()
            )
        }
    }

    override fun close() = detector.close()

    companion object {
        private const val MODEL = "efficientdet_lite0.tflite"
        private const val MIN_SCORE = 0.42f
        private const val MIN_OTHER_SCORE = 0.5f
        /** What the model takes; a bigger picture is only made smaller again. */
        const val INPUT_SIZE = 320

        /** Null when this phone cannot run it: Perch then goes on with motion only. */
        fun createOrNull(context: Context): ObjectDetector? = try {
            ObjectDetector(context)
        } catch (e: Throwable) { // a missing native library is an Error, not an Exception
            Log.e("Perch:ObjectDetector", "Object detection is not available on this phone", e)
            null
        }
    }
}
