package com.leitor.reflow

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset

/** Arquivos TXT: leitura (em "páginas" do Refluxo) e gravação conservando a codificação e as quebras de linha do original. */
object TxtBook {

    /** Texto lido do arquivo, já com quebras de linha "\n", e como foi codificado (para gravar do mesmo jeito). */
    class Decoded(val text: String, val utf8: Boolean, val bom: Boolean, val crlf: Boolean)

    private val WIN1252: Charset = try { Charset.forName("windows-1252") } catch (_: Throwable) { Charsets.ISO_8859_1 }

    fun decode(bytes: ByteArray): Decoded {
        var off = 0
        var bom = false
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            off = 3
            bom = true
        }
        // UTF-16 com marca de ordem: lê como tal e grava de volta em UTF-8 (caso raro)
        if (bytes.size >= 2 && ((bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) || (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()))) {
            val s = String(bytes, Charsets.UTF_16)
            return finish(s, utf8 = true, bom = false)
        }
        val buf = ByteBuffer.wrap(bytes, off, bytes.size - off)
        val s: String
        val utf8: Boolean
        val r = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(buf).toString()
        } catch (_: Throwable) { null }
        if (r != null) {
            s = r
            utf8 = true
        } else {
            s = String(bytes, off, bytes.size - off, WIN1252) // TXT antigo (Windows): acentos em 1 byte
            utf8 = false
        }
        return finish(s, utf8, bom)
    }

    private fun finish(raw: String, utf8: Boolean, bom: Boolean): Decoded {
        val crlf = raw.contains("\r\n")
        val t = raw.replace("\r\n", "\n").replace('\r', '\n')
        return Decoded(t, utf8, bom, crlf)
    }

    /** Bytes para gravar [text] (com "\n") do mesmo jeito que o arquivo era: codificação, marca BOM e quebras de linha. */
    fun encode(text: String, like: Decoded): ByteArray {
        val t = if (like.crlf) text.replace("\n", "\r\n") else text
        if (!like.utf8 && WIN1252.newEncoder().canEncode(t)) return t.toByteArray(WIN1252)
        val body = t.toByteArray(Charsets.UTF_8)
        if (!like.bom) return body
        return byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + body
    }

    fun readText(file: File): Decoded = decode(file.readBytes())

    /** Divide o texto em "páginas" de tamanho parecido, sem partir linhas curtas. */
    fun load(file: File): EpubBook.Result {
        val dec = readText(file)
        val limit = EpubBook.PAGE_CHARS
        val pages = ArrayList<EpubBook.Page>()
        val cur = StringBuilder()
        fun flush() {
            if (cur.isNotEmpty()) {
                pages.add(EpubBook.Page(cur.toString().trimEnd('\n'), emptyList()))
                cur.setLength(0)
            }
        }
        for (line0 in dec.text.split('\n')) {
            var line = line0
            // linha maior que a página: parte nos espaços
            while (line.length > limit) {
                var cut = line.lastIndexOf(' ', limit)
                if (cut < limit / 2) cut = limit
                if (cur.isNotEmpty()) flush()
                pages.add(EpubBook.Page(line.substring(0, cut).trimEnd(), emptyList()))
                line = line.substring(cut).trimStart()
            }
            if (cur.isNotEmpty() && cur.length + line.length + 1 > limit) flush()
            cur.append(line).append('\n')
        }
        flush()
        if (pages.isEmpty()) pages.add(EpubBook.Page("", emptyList()))
        return EpubBook.Result(pages, emptyList())
    }
}
