package com.leitor.reflow

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset

/**
 * Arquivos .rtf: texto, parágrafos, tabelas (uma linha por parágrafo) e figuras PNG/JPEG, convertidos
 * para um EPUB simples lido pelo [EpubBook].
 */
object RtfBook {

    private const val MAX_FILE = 60 * 1024 * 1024

    /** Grupos que não fazem parte do texto. */
    private val hidden = setOf(
        "colortbl", "stylesheet", "info", "header", "headerl", "headerr", "headerf", "footer", "footerl",
        "footerr", "footerf", "fldinst", "nonshppict", "objdata", "themedata", "datastore", "xmlnstbl",
        "listtable", "listoverridetable", "rsidtbl", "latentstyles", "filetbl", "revtbl", "generator", "sp"
    )

    private data class State(var skip: Boolean, var uc: Int, var font: Int, var fontTable: Boolean, var pict: Boolean)

    fun isRtf(file: File): Boolean = file.inputStream().use { i ->
        val b = ByteArray(5)
        i.read(b) == 5 && String(b, Charsets.ISO_8859_1) == "{\\rtf"
    }

    fun toEpub(src: File, dest: File) {
        require(src.length() <= MAX_FILE) { "arquivo grande demais" }
        val d = src.readBytes()
        require(d.size > 5 && String(d, 0, 5, Charsets.ISO_8859_1) == "{\\rtf") { "este arquivo não é um RTF válido" }

        val book = EpubOut()
        val body = StringBuilder()
        val para = StringBuilder()
        val bytes = ByteArrayOutputStream() // bytes de 8 bits ainda não convertidos
        val pict = ByteArrayOutputStream()
        var pictKnown = false
        var nibble = -1
        var defaultCharset = charsetFor(1252)
        var defaultFont = -1
        val fonts = HashMap<Int, Charset>()
        val stack = ArrayList<State>()
        var s = State(false, 1, -1, false, false)
        var fallback = 0 // caracteres a pular depois de um \u
        var star = false

        fun flushBytes() {
            if (bytes.size() == 0) return
            para.append(EpubOut.esc(String(bytes.toByteArray(), fonts[s.font] ?: defaultCharset)))
            bytes.reset()
        }
        fun text(t: String) {
            if (s.skip || s.fontTable || s.pict) return
            flushBytes()
            para.append(EpubOut.esc(t))
        }
        fun endParagraph() {
            flushBytes()
            if (para.isNotBlank()) body.append("<p>").append(para).append("</p>")
            para.setLength(0)
        }
        fun endChapter() {
            endParagraph()
            if (body.isNotEmpty()) book.chapter(body.toString())
            body.setLength(0)
        }
        fun endPicture() {
            if (pictKnown && pict.size() > 0) book.image(pict.toByteArray())?.let {
                flushBytes()
                para.append("<img src=\"").append(it).append("\"/>")
            }
            pict.reset()
            pictKnown = false
            nibble = -1
        }

        var i = 0
        while (i < d.size) {
            val c = d[i].toInt().toChar()
            if (c == '{') {
                flushBytes()
                stack.add(s.copy())
                i++
                fallback = 0
            } else if (c == '}') {
                flushBytes()
                val old = s
                s = stack.removeLastOrNull() ?: s
                if (old.pict && !s.pict) endPicture()
                i++
                fallback = 0
                star = false
            } else if (c == '\\' && i + 1 < d.size) {
                val n = (d[i + 1].toInt() and 255).toChar()
                if (n in 'a'..'z' || n in 'A'..'Z') {
                    var j = i + 1
                    while (j < d.size && (d[j].toInt().toChar()).let { it in 'a'..'z' || it in 'A'..'Z' }) j++
                    val word = String(d, i + 1, j - i - 1, Charsets.ISO_8859_1)
                    var k = j
                    if (k < d.size && d[k].toInt().toChar() == '-') k++
                    while (k < d.size && d[k].toInt().toChar() in '0'..'9') k++
                    val value = String(d, j, k - j, Charsets.ISO_8859_1).toIntOrNull()
                    if (k < d.size && d[k].toInt().toChar() == ' ') k++
                    i = k
                    if (star) { // {\*\xxx ...}: destino opcional; só alguns interessam
                        star = false
                        if (word != "shppict" && word != "shpinst") s.skip = true
                    }
                    when (word) {
                        "par", "row", "sect" -> if (!s.skip) endParagraph()
                        "page" -> if (!s.skip) endChapter()
                        "line" -> if (!s.skip) { flushBytes(); para.append("<br/>") }
                        "cell", "nestcell" -> text(" | ")
                        "tab" -> text(" ")
                        "emdash" -> text("—")
                        "endash" -> text("–")
                        "bullet" -> text("•")
                        "lquote" -> text("‘")
                        "rquote" -> text("’")
                        "ldblquote" -> text("“")
                        "rdblquote" -> text("”")
                        "u" -> if (value != null) {
                            text((if (value < 0) value + 65536 else value).toChar().toString())
                            fallback = s.uc
                        }
                        "uc" -> s.uc = (value ?: 1).coerceIn(0, 16)
                        "ansicpg" -> if (value != null) defaultCharset = charsetFor(value)
                        "mac" -> defaultCharset = charsetFor(10000)
                        "deff" -> { defaultFont = value ?: -1; s.font = defaultFont }
                        "plain" -> { flushBytes(); s.font = defaultFont }
                        "f" -> { flushBytes(); s.font = value ?: s.font }
                        "fonttbl" -> s.fontTable = true
                        "fcharset" -> if (s.fontTable && value != null) codepageOf(value)?.let { fonts[s.font] = charsetFor(it) }
                        "cpg" -> if (s.fontTable && value != null) fonts[s.font] = charsetFor(value)
                        "pict" -> if (!s.skip) { s.pict = true; pict.reset(); pictKnown = false; nibble = -1 }
                        "pngblip", "jpegblip" -> pictKnown = true
                        "bin" -> {
                            val len = (value ?: 0).coerceIn(0, d.size - i)
                            if (s.pict) pict.write(d, i, len)
                            i += len
                        }
                        else -> if (word in hidden) s.skip = true
                    }
                } else if (n == '\'' && i + 3 < d.size) {
                    val v = String(d, i + 2, 2, Charsets.ISO_8859_1).toIntOrNull(16)
                    i += 4
                    if (fallback > 0) fallback--
                    else if (v != null && !s.skip && !s.fontTable && !s.pict) bytes.write(v)
                } else {
                    i += 2
                    when (n) {
                        '*' -> star = true
                        '\\', '{', '}' -> text(n.toString())
                        '~' -> text("\u00A0")
                        '_' -> text("-")
                        '\r', '\n' -> if (!s.skip) endParagraph()
                    }
                }
            } else {
                i++
                if (c == '\r' || c == '\n') continue
                if (s.pict) {
                    val v = Character.digit(c, 16)
                    if (v >= 0 && !s.skip) {
                        if (nibble < 0) nibble = v else { pict.write(nibble * 16 + v); nibble = -1 }
                    }
                } else if (fallback > 0) fallback--
                else if (!s.skip && !s.fontTable) bytes.write(d[i - 1].toInt() and 255)
            }
        }
        endChapter()
        require(book.chapters > 0) { "RTF sem texto" }
        book.write(dest)
    }

    private fun codepageOf(charset: Int): Int? = when (charset) {
        0 -> 1252; 77 -> 10000; 128 -> 932; 129 -> 949; 134 -> 936; 136 -> 950; 161 -> 1253; 162 -> 1254
        163 -> 1258; 177 -> 1255; 178 -> 1256; 186 -> 1257; 204 -> 1251; 222 -> 874; 238 -> 1250
        else -> null
    }

    private fun charsetFor(cp: Int): Charset {
        val names = when (cp) {
            65001 -> listOf("UTF-8")
            932 -> listOf("windows-31j", "Shift_JIS")
            936 -> listOf("GBK", "GB2312")
            949 -> listOf("x-windows-949", "EUC-KR")
            950 -> listOf("Big5")
            874 -> listOf("x-windows-874", "TIS-620")
            10000 -> listOf("x-MacRoman", "MacRoman")
            437, 850 -> listOf("IBM$cp")
            else -> listOf("windows-$cp")
        }
        for (n in names) try { return Charset.forName(n) } catch (_: Exception) {}
        return Charsets.ISO_8859_1
    }
}
