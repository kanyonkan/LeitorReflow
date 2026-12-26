package com.leitor.reflow

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Leitor de MOBI (Kindle): desmonta o arquivo e o converte num EPUB simples, que é lido pelo
 * [EpubBook] (mesmas páginas, figuras e links). Aceita as compressões PalmDOC e HUFF/CDIC.
 * Livros protegidos (DRM) não podem ser abertos.
 */
object MobiBook {

    private const val MAX_TEXT = 40 * 1024 * 1024
    private val latin1 = Charsets.ISO_8859_1 // 1 caractere = 1 byte: preserva as posições dos links

    fun toEpub(src: File, dest: File) {
        val data = src.readBytes()
        require(data.size > 86 && String(data, 60, 8, latin1).let { it == "BOOKMOBI" || it == "TEXtREAd" }) {
            "este arquivo não é um MOBI válido"
        }
        val count = u16(data, 76)
        require(count > 1 && 78 + count * 8 <= data.size) { "MOBI danificado" }
        val offs = IntArray(count + 1) { if (it < count) u32(data, 78 + it * 8) else data.size }
        fun record(i: Int): ByteArray {
            if (i < 0 || i >= count) return ByteArray(0)
            val a = offs[i].coerceIn(0, data.size)
            val b = offs[i + 1].coerceIn(a, data.size)
            return data.copyOfRange(a, b)
        }

        val r0 = record(0)
        require(r0.size >= 16) { "MOBI danificado" }
        val compression = u16(r0, 0)
        val textLength = u32(r0, 4)
        val textRecords = u16(r0, 8)
        require(u16(r0, 12) == 0) { "MOBI protegido por DRM não pode ser aberto" }

        val isMobi = r0.size >= 132 && String(r0, 16, 4, latin1) == "MOBI"
        val headerLen = if (isMobi) u32(r0, 20) else 0
        val charset = if (isMobi && u32(r0, 28) == 65001) Charsets.UTF_8 else charset("windows-1252")
        val version = if (isMobi) u32(r0, 36) else 0
        val firstImage = if (isMobi) u32(r0, 108) else -1
        val trailFlags = if (isMobi && headerLen >= 0xE4 && version >= 5 && r0.size >= 244) u16(r0, 242) else 0
        var coverOffset = -1
        if (isMobi && u32(r0, 128) and 0x40 != 0) {
            var p = 16 + headerLen
            if (p + 12 <= r0.size && String(r0, p, 4, latin1) == "EXTH") {
                var n = u32(r0, p + 8)
                p += 12
                while (n-- > 0 && p + 8 <= r0.size) {
                    val type = u32(r0, p)
                    val len = u32(r0, p + 4)
                    if (len < 8 || p + len > r0.size) break
                    if (type == 201 && len >= 12) coverOffset = u32(r0, p + 8)
                    p += len
                }
            }
        }

        // ------------------------------------------------------------ texto
        val huff = if (compression == 17480) {
            require(isMobi && r0.size >= 120) { "MOBI danificado" }
            val first = u32(r0, 112)
            val n = u32(r0, 116)
            Huff(record(first), (1 until n).map { record(first + it) })
        } else null
        require(compression == 1 || compression == 2 || huff != null) { "compressão do MOBI não suportada" }
        val out = ByteArrayOutputStream()
        for (i in 1..textRecords) {
            var rec = record(i)
            rec = rec.copyOf((rec.size - trailingSize(rec, trailFlags)).coerceAtLeast(0))
            when {
                huff != null -> huff.unpack(rec, out, 0)
                compression == 2 -> palmDoc(rec, out)
                else -> out.write(rec)
            }
            require(out.size() <= MAX_TEXT) { "MOBI grande demais" }
        }
        var raw = out.toByteArray()
        if (textLength in 1 until raw.size) raw = raw.copyOf(textLength)

        // formato KF8: depois do texto vêm as folhas de estilo; a tabela FDST diz onde o texto acaba
        if (version >= 8 && r0.size >= 200) {
            val fdst = record(u32(r0, 192))
            if (fdst.size >= 20 && String(fdst, 0, 4, latin1) == "FDST") {
                val end = u32(fdst, 16)
                if (end in 1 until raw.size) raw = raw.copyOf(end)
            }
        }

        // ------------------------------------------------------------ figuras
        val images = LinkedHashMap<Int, Pair<String, ByteArray>>() // número (1..) -> (nome, bytes)
        fun image(n: Int): String? {
            if (firstImage <= 0 || n < 1) return null
            images[n]?.let { return it.first }
            val b = record(firstImage + n - 1)
            val ext = imageExt(b) ?: return null
            val name = "img$n.$ext"
            images[n] = Pair(name, b)
            return name
        }

        // ------------------------------------------------------------ marcação
        var text = String(raw, latin1)

        // links do formato KF8 ("kindle:pos:fid:N:off:M"): posição M dentro do fragmento N do texto
        val fragments = if (version >= 8 && r0.size >= 256) fragmentStarts(::record, u32(r0, 248), u32(r0, 252)) else emptyList()
        val kindlePos = Regex("kindle:pos:fid:([0-9A-V]+):off:([0-9A-V]+)")
        fun position(m: MatchResult): Int? {
            val start = fragments.getOrNull(m.groupValues[1].toIntOrNull(32) ?: return null) ?: return null
            return start + (m.groupValues[2].toIntOrNull(32) ?: return null)
        }

        // links do MOBI antigo apontam para a posição (em bytes) no texto: põe uma âncora em cada uma
        val targets = Regex("(?i)\\bfilepos\\s*=\\s*[\"']?0*(\\d{1,9})").findAll(text)
            .map { it.groupValues[1].toInt() }.filter { it < text.length }.toSortedSet()
        kindlePos.findAll(text).mapNotNull { position(it) }.filter { it in text.indices }.forEach { targets.add(it) }
        if (targets.isNotEmpty()) {
            val sb = StringBuilder(text.length + targets.size * 24)
            var last = 0
            for (t in targets) {
                // nunca no meio de uma etiqueta (nem de um caractere UTF-8)
                var p = t
                val lt = text.lastIndexOf('<', p)
                if (lt >= 0 && text.indexOf('>', lt) >= p) p = lt
                else if (charset == Charsets.UTF_8) while (p > 0 && text[p].code and 0xC0 == 0x80) p--
                if (p < last) p = last
                sb.append(text, last, p).append("<a id=\"fp").append(t).append("\"></a>")
                last = p
            }
            sb.append(text, last, text.length)
            text = sb.toString()
        }

        // capítulos: quebras de página do MOBI ou o começo de cada parte do KF8
        val chapters = text.split(Regex("(?i)<\\s*mbp:pagebreak[^>]*>|</\\s*mbp:pagebreak\\s*>|(?=<\\?xml )"))
            .filter { it.isNotBlank() }
        val anchorChapter = HashMap<String, Int>()
        val anchorRe = Regex("<a id=\"(fp\\d+)\"></a>")
        chapters.forEachIndexed { i, c -> anchorRe.findAll(c).forEach { anchorChapter[it.groupValues[1]] = i } }

        val imgRe = Regex("(?i)<img\\b[^>]*>")
        val recRe = Regex("(?i)\\brecindex\\s*=\\s*[\"']?(\\d+)")
        val embedRe = Regex("(?i)kindle:embed:([0-9A-V]+)")
        val linkRe = Regex("(?i)\\bfilepos\\s*=\\s*[\"']?0*(\\d{1,9})[\"']?")
        val used = HashSet<Int>()
        val docs = chapters.map { c ->
            var h = imgRe.replace(c) { m ->
                val n = recRe.find(m.value)?.groupValues?.get(1)?.toIntOrNull()
                    ?: embedRe.find(m.value)?.groupValues?.get(1)?.toIntOrNull(32)
                val name = if (n != null) image(n) else null
                if (name != null) {
                    used.add(n!!)
                    "<img src=\"$name\"/>"
                } else ""
            }
            h = linkRe.replace(h) { m ->
                val id = "fp" + m.groupValues[1].toInt()
                val ch = anchorChapter[id]
                if (ch == null) "" else "href=\"c$ch.xhtml#$id\""
            }
            h = Regex("(?i)\\bhref\\s*=\\s*[\"']kindle:pos:fid:([0-9A-V]+):off:([0-9A-V]+)[\"']").replace(h) { m ->
                val id = "fp" + position(m)
                val ch = anchorChapter[id]
                if (ch == null) "" else "href=\"c$ch.xhtml#$id\""
            }
            // o conteúdo é reescrito em UTF-8 (sem a declaração de codificação original)
            String(h.toByteArray(latin1), charset).replace(Regex("<\\?xml[^>]*\\?>"), "")
        }.toMutableList()
        require(docs.isNotEmpty()) { "MOBI sem texto" }

        // capa, se o texto não a mostrar
        val cover = if (coverOffset >= 0 && (coverOffset + 1) !in used) image(coverOffset + 1) else null

        // ------------------------------------------------------------ EPUB
        ZipOutputStream(dest.outputStream().buffered()).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            fun page(body: String) =
                ("<html><head><meta charset=\"utf-8\"/></head><body>$body</body></html>").toByteArray(Charsets.UTF_8)
            put("META-INF/container.xml",
                "<container><rootfiles><rootfile full-path=\"content.opf\"/></rootfiles></container>".toByteArray())
            val manifest = StringBuilder()
            val spine = StringBuilder()
            fun item(id: String, href: String) {
                manifest.append("<item id=\"$id\" href=\"$href\"/>")
                spine.append("<itemref idref=\"$id\"/>")
            }
            if (cover != null) {
                item("capa", "capa.xhtml")
                put("capa.xhtml", page("<img src=\"$cover\"/>"))
            }
            docs.forEachIndexed { i, d ->
                item("c$i", "c$i.xhtml")
                // no KF8 cada parte traz o próprio <html>/<body>; o leitor junta tudo num corpo só
                put("c$i.xhtml", if (d.trimStart().startsWith("<html", true)) d.toByteArray(Charsets.UTF_8) else page(d))
            }
            put("content.opf",
                "<package><manifest>$manifest</manifest><spine>$spine</spine></package>".toByteArray())
            for ((name, bytes) in images.values) put(name, bytes)
        }
    }

    /**
     * Onde começa cada fragmento no texto do KF8. O texto é: esqueleto 1, seus fragmentos, esqueleto 2,
     * seus fragmentos... As duas tabelas (esqueletos e fragmentos) dão as quantidades e os tamanhos.
     */
    private fun fragmentStarts(record: (Int) -> ByteArray, fragIndex: Int, skelIndex: Int): List<Int> = try {
        val frags = readIndex(record, fragIndex)
        val starts = ArrayList<Int>()
        var next = 0
        for (skel in readIndex(record, skelIndex)) {
            val span = skel[6] ?: break
            var p = span[0] + span[1]
            repeat(skel[1]?.get(0) ?: 0) {
                starts.add(p)
                p += frags[next++][6]!![1]
            }
        }
        starts
    } catch (_: Exception) {
        emptyList() // tabela ausente ou fora do padrão: o livro abre, só sem esses links
    }

    /** Lê uma tabela INDX: para cada entrada, os valores de cada campo (tag). */
    private fun readIndex(record: (Int) -> ByteArray, first: Int): List<Map<Int, List<Int>>> {
        val head = record(first)
        require(String(head, 0, 4, latin1) == "INDX")
        val tagx = u32(head, 4)
        require(String(head, tagx, 4, latin1) == "TAGX")
        val controlBytes = u32(head, tagx + 8)
        val table = (tagx + 12 until tagx + u32(head, tagx + 4) step 4).map { p ->
            IntArray(4) { head[p + it].toInt() and 255 } // campo, valores por item, máscara, fim
        }
        val out = ArrayList<Map<Int, List<Int>>>()
        for (r in 1..u32(head, 24)) {
            val rec = record(first + r)
            val idxt = u32(rec, 20)
            for (e in 0 until u32(rec, 24)) {
                var p = u16(rec, idxt + 4 + e * 2)
                p += 1 + (rec[p].toInt() and 255) // pula o nome da entrada
                var control = p
                p += controlBytes
                fun number(): Int { // 7 bits por byte; o bit alto marca o último
                    var v = 0
                    while (true) {
                        val b = rec[p++].toInt() and 255
                        v = (v shl 7) or (b and 0x7F)
                        if (b and 0x80 != 0) return v
                    }
                }
                val present = ArrayList<IntArray>() // campo, itens (-1 = por bytes), bytes, valores por item
                for (t in table) {
                    if (t[3] == 1) { control++; continue }
                    var v = rec[control].toInt() and t[2]
                    if (v == 0) continue
                    if (v == t[2] && Integer.bitCount(t[2]) > 1) {
                        present.add(intArrayOf(t[0], -1, number(), t[1]))
                    } else {
                        v = v shr Integer.numberOfTrailingZeros(t[2])
                        present.add(intArrayOf(t[0], v, 0, t[1]))
                    }
                }
                val map = HashMap<Int, List<Int>>()
                for (t in present) {
                    val values = ArrayList<Int>()
                    if (t[1] >= 0) repeat(t[1] * t[3]) { values.add(number()) }
                    else {
                        val end = p + t[2]
                        while (p < end) values.add(number())
                    }
                    map[t[0]] = values
                }
                out.add(map)
            }
        }
        return out
    }

    private fun u16(b: ByteArray, p: Int): Int =
        ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255)

    private fun u32(b: ByteArray, p: Int): Int = (u16(b, p) shl 16) or u16(b, p + 2)

    private fun imageExt(b: ByteArray): String? = when {
        b.size < 8 -> null
        b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "jpg"
        b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "png"
        b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() -> "gif"
        b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte() -> "bmp"
        else -> null
    }

    /** Bytes extras no fim de cada registro de texto, que não fazem parte do texto comprimido. */
    private fun trailingSize(rec: ByteArray, flags: Int): Int {
        var total = 0
        var f = flags shr 1
        while (f != 0) {
            if (f and 1 != 0) {
                // tamanho gravado de trás para a frente, 7 bits por byte
                var pos = rec.size - total - 1
                var shift = 0
                var size = 0
                while (pos >= 0) {
                    val v = rec[pos].toInt() and 255
                    size = size or ((v and 0x7F) shl shift)
                    shift += 7
                    pos--
                    if (v and 0x80 != 0 || shift >= 28) break
                }
                total += size
            }
            f = f shr 1
        }
        if (flags and 1 != 0) {
            val p = rec.size - total - 1
            if (p >= 0) total += (rec[p].toInt() and 3) + 1
        }
        return total
    }

    private fun palmDoc(src: ByteArray, out: ByteArrayOutputStream) {
        val buf = ByteArray(16384)
        var n = 0
        var i = 0
        fun add(b: Int) {
            if (n < buf.size) buf[n++] = b.toByte()
        }
        while (i < src.size) {
            val c = src[i++].toInt() and 255
            if (c in 1..8) {
                var k = c
                while (k-- > 0 && i < src.size) add(src[i++].toInt())
            } else if (c < 0x80) {
                add(c)
            } else if (c >= 0xC0) {
                add(32)
                add(c xor 0x80)
            } else if (i < src.size) {
                val v = (c shl 8) or (src[i++].toInt() and 255)
                val dist = (v and 0x3FFF) shr 3
                var len = (v and 7) + 3
                if (dist in 1..n) while (len-- > 0) add(buf[n - dist].toInt())
            }
        }
        out.write(buf, 0, n)
    }

    /** Descompressão HUFF/CDIC (usada por muitos livros comprados ou gerados pelo KindleGen). */
    private class Huff(huff: ByteArray, cdics: List<ByteArray>) {
        private val dict1 = IntArray(256)
        private val minCode = LongArray(33)
        private val maxCode = LongArray(33)
        private val phrases = ArrayList<ByteArray>()
        private val literal = ArrayList<Boolean>() // false: a frase ainda está comprimida

        init {
            require(huff.size > 24 && String(huff, 0, 4, latin1) == "HUFF") { "MOBI danificado" }
            val off1 = u32(huff, 8)
            val off2 = u32(huff, 12)
            for (i in 0 until 256) dict1[i] = u32(huff, off1 + i * 4)
            for (len in 1..32) {
                val lo = u32(huff, off2 + (len - 1) * 8).toLong() and 0xFFFFFFFFL
                val hi = u32(huff, off2 + (len - 1) * 8 + 4).toLong() and 0xFFFFFFFFL
                minCode[len] = lo shl (32 - len)
                maxCode[len] = ((hi + 1) shl (32 - len)) - 1
            }
            for (c in cdics) {
                require(c.size > 16 && String(c, 0, 4, latin1) == "CDIC") { "MOBI danificado" }
                val total = u32(c, 8)
                val bits = u32(c, 12)
                val n = minOf(1 shl bits, total - phrases.size)
                for (i in 0 until n) {
                    val off = u16(c, 16 + i * 2)
                    val len = u16(c, 16 + off)
                    val a = 18 + off
                    phrases.add(c.copyOfRange(a, (a + (len and 0x7FFF)).coerceAtMost(c.size)))
                    literal.add(len and 0x8000 != 0)
                }
            }
        }

        fun unpack(src: ByteArray, out: ByteArrayOutputStream, depth: Int) {
            require(depth < 32) { "MOBI danificado" }
            var bitsLeft = src.size * 8L
            val data = src.copyOf(src.size + 8)
            fun word(p: Int): Long {
                var v = 0L
                for (k in 0 until 8) v = (v shl 8) or (if (p + k < data.size) data[p + k].toLong() and 255 else 0)
                return v
            }
            var pos = 0
            var x = word(0)
            var n = 32
            while (true) {
                if (n <= 0) {
                    pos += 4
                    x = word(pos)
                    n += 32
                }
                val code = (x ushr n) and 0xFFFFFFFFL
                val v = dict1[(code ushr 24).toInt()]
                var len = v and 0x1F
                require(len > 0) { "MOBI danificado" }
                var max = (((v ushr 8).toLong() + 1) shl (32 - len)) - 1
                if (v and 0x80 == 0) {
                    while (len < 32 && code < minCode[len]) len++
                    max = maxCode[len]
                }
                n -= len
                bitsLeft -= len
                if (bitsLeft < 0) break
                val r = ((max - code) ushr (32 - len)).toInt()
                require(r in phrases.indices) { "MOBI danificado" }
                if (!literal[r]) {
                    val sub = ByteArrayOutputStream()
                    val packed = phrases[r]
                    phrases[r] = ByteArray(0)
                    unpack(packed, sub, depth + 1)
                    phrases[r] = sub.toByteArray()
                    literal[r] = true
                }
                out.write(phrases[r])
                require(out.size() <= MAX_TEXT) { "MOBI grande demais" }
            }
        }
    }
}
