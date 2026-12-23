package com.perch.cam.streaming

import androidx.camera.core.ImageProxy
import com.perch.cam.camera.Brightening

/**
 * Receives camera analysis frames. Called on the analysis thread; implementations must finish
 * with the frame before returning and must not close it (the camera engine owns it).
 */
fun interface FrameSink {
    /** [brighten] is set at night: how to make this frame easier to see. */
    fun onFrame(image: ImageProxy, brighten: Brightening?)
}
