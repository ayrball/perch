package com.perch.cam.streaming

import androidx.camera.core.ImageProxy
import com.perch.cam.camera.Brightening

/** Hands each camera frame to several sinks (direct viewers, and the optional media server). */
class FrameFanOut(private vararg val sinks: FrameSink) : FrameSink {
    override fun onFrame(image: ImageProxy, brighten: Brightening?) = sinks.forEach { it.onFrame(image, brighten) }
}
