package com.leitor.reflow

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Monta o EPUB mínimo usado para exibir RTF e apresentações: um arquivo por capítulo, mais as figuras. */
internal class EpubOut {
    private val pages = ArrayList<String>()
    private val images = ArrayList<Pair<String, ByteArray>>()
    val chapters: Int get() = pages.size

    fun chapter(body: String) { pages.add(body) }

    /** Guarda a figura e devolve o nome dela, ou null se o formato não puder ser exibido. */
    fun image(b: ByteArray): String? {
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 255 else -1
        val ext = when {
            at(0) == 0xFF && at(1) == 0xD8 -> "jpg"
            at(0) == 0x89 && at(1) == 0x50 -> "png"
            at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 -> "gif"
            at(0) == 0x42 && at(1) == 0x4D -> "bmp"
            else -> return null
        }
        val name = "img${images.size + 1}.$ext"
        images.add(name to b)
        return name
    }

    fun write(dest: File) {
        ZipOutputStream(dest.outputStream().buffered()).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("META-INF/container.xml",
                "<container><rootfiles><rootfile full-path=\"content.opf\"/></rootfiles></container>".toByteArray())
            val manifest = StringBuilder()
            val spine = StringBuilder()
            pages.forEachIndexed { i, body ->
                manifest.append("<item id=\"c$i\" href=\"c$i.xhtml\"/>")
                spine.append("<itemref idref=\"c$i\"/>")
                put("c$i.xhtml", "<html><head><meta charset=\"utf-8\"/></head><body>$body</body></html>".toByteArray(Charsets.UTF_8))
            }
            put("content.opf", "<package><manifest>$manifest</manifest><spine>$spine</spine></package>".toByteArray())
            for ((name, bytes) in images) put(name, bytes)
        }
    }

    companion object {
        fun esc(t: String): String = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        fun readLimited(input: InputStream, max: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toByteArray()
                if (out.size() + n > max) return null
                out.write(buf, 0, n)
            }
        }
    }
}
