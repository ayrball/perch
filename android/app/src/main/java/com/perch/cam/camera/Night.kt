package com.perch.cam.camera

import kotlin.math.ln
import kotlin.math.pow

enum class NightMode { AUTO, ON, OFF }

/**
 * Decides when it is dark. The picture alone does not tell: the camera brightens a dark room by
 * itself, so how long and how strongly it had to collect light counts too. The two limits are far
 * apart and must hold for some seconds, so the camera does not switch back and forth.
 */
class NightPolicy {
    private var night = false
    private var sinceMs = -1L

    /** [exposureMs] and [iso] are null when the phone does not report them. */
    fun update(nowMs: Long, mode: NightMode, mean: Int, exposureMs: Float?, iso: Int?): Boolean {
        if (mode != NightMode.AUTO) {
            sinceMs = -1
            night = mode == NightMode.ON
            return night
        }
        val dark: Boolean
        val light: Boolean
        if (exposureMs != null && iso != null && exposureMs > 0 && iso > 0) {
            val scene = mean / (exposureMs * iso / 100f)
            // Almost black is dark, whatever the phone says about its exposure.
            dark = scene < DARK_SCENE || mean < BLACK_MEAN
            light = scene > LIGHT_SCENE && mean > DARK_MEAN
        } else {
            dark = mean < DARK_MEAN
            light = mean > LIGHT_MEAN
        }
        val change = if (night) light else dark
        if (!change) {
            sinceMs = -1
        } else if (sinceMs < 0) {
            sinceMs = nowMs
        } else if (nowMs - sinceMs >= HOLD_MS) {
            night = !night
            sinceMs = -1
        }
        return night
    }

    private companion object {
        const val HOLD_MS = 4_000L
        const val DARK_SCENE = 0.25f
        const val LIGHT_SCENE = 0.7f
        const val BLACK_MEAN = 25
        const val DARK_MEAN = 45
        const val LIGHT_MEAN = 115
    }
}

/** Tables that make a dark picture brighter: black stays black, and the middle comes up. */
class Brightening(val luma: ByteArray, val chroma: ByteArray) {

    fun luma(value: Int): Int = luma[value].toInt() and 0xFF

    companion object {
        private const val TARGET_MEAN = 105f

        /** Null when the picture is bright enough. [dark], [bright]: its darkest and brightest parts. */
        fun of(mean: Int, dark: Int, bright: Int): Brightening? {
            if (mean >= 90) return null
            val black = (dark - 4).coerceIn(0, 40)
            val white = maxOf(bright + 12, black + 48).coerceAtMost(255)
            val middle = ((mean - black).toFloat() / (white - black)).coerceIn(0.02f, 0.95f)
            val gamma = (ln(TARGET_MEAN / 255f) / ln(middle)).coerceIn(0.4f, 1f)
            val luma = ByteArray(256) { v ->
                val t = ((v - black).toFloat() / (white - black)).coerceIn(0f, 1f)
                (255 * t.pow(gamma)).toInt().toByte()
            }
            // Colour is mostly noise in the dark, so it fades out.
            val colour = ((mean - 8) / 60f).coerceIn(0.15f, 1f)
            val chroma = ByteArray(256) { v -> (128 + ((v - 128) * colour).toInt()).toByte() }
            return Brightening(luma, chroma)
        }
    }
}

/** Turns the light on when a person is in view at night, and off a while after they left. */
class LightPolicy {
    private var ownLight = false
    private var lastPersonMs = 0L

    /** What to do with the light: true, false, or null to leave it alone. */
    fun update(nowMs: Long, enabled: Boolean, night: Boolean, person: Boolean, lightOn: Boolean): Boolean? {
        if (person) lastPersonMs = nowMs
        if (ownLight) {
            if (!lightOn) { ownLight = false; return null } // somebody turned it off by hand
            if (enabled && nowMs - lastPersonMs < STAY_MS) return null
            ownLight = false
            return false
        }
        if (!enabled || !night || !person || lightOn) return null
        ownLight = true
        return true
    }

    /** The light is on because of this policy, so the picture says nothing about the scene. */
    val isLighting: Boolean get() = ownLight

    private companion object {
        const val STAY_MS = 20_000L
    }
}
