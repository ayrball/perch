package com.perch.cam.control

import android.content.res.AssetManager
import java.io.IOException

class PageAsset(val bytes: ByteArray, val contentType: String)

/** The files of the built-in viewer web page. */
fun interface StaticPages {
    fun open(path: String): PageAsset?
}

/** Reads the web viewer that the build packs into the app's assets. */
class AssetPages(private val assets: AssetManager, private val root: String = "viewer") : StaticPages {

    override fun open(path: String): PageAsset? {
        val clean = normalize(path) ?: return null
        val type = CONTENT_TYPES[clean.substringAfterLast('.', "")] ?: return null
        return try {
            PageAsset(assets.open("$root/$clean").use { it.readBytes() }, type)
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        private val SAFE_PATH = Regex("""[A-Za-z0-9_-][A-Za-z0-9_.-]*(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*""")
        private val CONTENT_TYPES = mapOf(
            "html" to "text/html; charset=utf-8",
            "js" to "text/javascript; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "svg" to "image/svg+xml",
            "png" to "image/png",
            "woff2" to "font/woff2"
        )

        /** Null for anything that could leave the page's folder. */
        fun normalize(path: String): String? {
            val p = path.trimStart('/').ifEmpty { "index.html" }
            return p.takeIf { SAFE_PATH.matches(it) }
        }
    }
}
