package com.perch.cam.streaming

data class StreamConfig(
    /** WHIP endpoint of the media server, e.g. `http://192.168.1.100:8889/perch/whip`. */
    val whipUrl: String,
    /**
     * Optional publish credentials: "user:password" for MediaMTX's built-in users (sent as HTTP
     * Basic auth) or a token (sent as a bearer token). See [WhipClient.authorizationHeader].
     */
    val credential: String = "",
    val maxWidth: Int = 1280,
    val maxHeight: Int = 720,
    val fps: Int = DEFAULT_FPS,
    val bitrateKbps: Int = 2000
) {
    companion object {
        const val DEFAULT_FPS = 24
    }
}
