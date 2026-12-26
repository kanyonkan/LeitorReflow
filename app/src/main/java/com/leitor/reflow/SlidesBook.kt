package com.leitor.reflow

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.util.zip.ZipFile

/**
 * Apresentações .ppt (97-2003) e .pptx: cada slide vira um capítulo (texto, tabelas e figuras) de um
 * EPUB simples, lido pelo [EpubBook]. O desenho do slide (posições, cores, fundo) não é reproduzido.
 */
object SlidesBook {

    private const val MAX_PART = 12 * 1024 * 1024
    private const val MAX_IMAGES = 80 * 1024 * 1024

    fun toEpub(src: File, dest: File) {
        require(src.length() <= 200L * 1024 * 1024) { "arquivo grande demais" }
        val head = src.inputStream().use { i -> ByteArray(2).also { i.read(it) } }
        val book = EpubOut()
        // decide pelo conteúdo, não pela extensão (há arquivos com o nome trocado)
        if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) pptx(src, book) else ppt(src, book)
        require(book.chapters > 0) { "apresentação sem texto nem figuras" }
        book.write(dest)
    }

    // ------------------------------------------------------------------ PPTX

    private fun pptx(src: File, book: EpubOut) {
        ZipFile(src).use { zip ->
            fun bytes(path: String): ByteArray? {
                val e = zip.getEntry(path) ?: return null
                return zip.getInputStream(e).use { EpubOut.readLimited(it, MAX_PART) }
            }
            fun xml(path: String) = bytes(path)?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }
            fun rels(path: String): Map<String, String> {
                val dir = path.substringBeforeLast('/')
                val doc = xml("$dir/_rels/${path.substringAfterLast('/')}.rels") ?: return emptyMap()
                return doc.getElementsByTag("Relationship").toList().filter { it.attr("TargetMode") != "External" }.associate {
                    val t = it.attr("Target")
                    val parts = ArrayList<String>()
                    for (p in (if (t.startsWith("/")) t else "$dir/$t").split('/')) {
                        if (p == "..") parts.removeLastOrNull() else if (p.isNotEmpty() && p != ".") parts.add(p)
                    }
                    it.attr("Id") to parts.joinToString("/")
                }
            }

            val main = "ppt/presentation.xml"
            val pres = requireNotNull(xml(main)) { "este arquivo não é uma apresentação válida" }
            val presRels = rels(main)
            val images = HashMap<String, String?>()
            var total = 0
            pres.getElementsByTag("p:sldId").forEachIndexed { n, id ->
                val path = presRels[id.attr("r:id")] ?: return@forEachIndexed
                val slide = xml(path) ?: return@forEachIndexed
                val slideRels = rels(path)
                val title = StringBuilder()
                val body = StringBuilder()

                fun paragraph(p: Element): String {
                    val sb = StringBuilder()
                    for (c in p.children()) when (c.tagName()) {
                        "a:r", "a:fld" -> sb.append(EpubOut.esc(c.getElementsByTag("a:t").joinToString("") { it.wholeText() }))
                        "a:br" -> sb.append("<br/>")
                    }
                    return sb.toString()
                }

                fun walk(e: Element) {
                    when (e.tagName()) {
                        "p:sp" -> {
                            val ph = e.getElementsByTag("p:ph").firstOrNull()
                            val type = ph?.attr("type") ?: ""
                            val isTitle = type == "title" || type == "ctrTitle"
                            if (type == "sldNum" || type == "dt" || type == "ftr") return
                            val list = ph != null && !isTitle && (type == "" || type == "body" || type == "obj")
                            for (p in e.getElementsByTag("a:p")) {
                                val t = paragraph(p)
                                if (t.isBlank()) continue
                                val bullet = list && p.getElementsByTag("a:buNone").isEmpty()
                                if (isTitle) title.append("<h2>").append(t).append("</h2>")
                                else body.append(if (bullet) "<p>• " else "<p>").append(t).append("</p>")
                            }
                        }
                        "a:tbl" -> for (row in e.getElementsByTag("a:tr")) {
                            val cells = row.getElementsByTag("a:tc").map { cell ->
                                cell.getElementsByTag("a:p").joinToString(" ") { paragraph(it) }
                            }
                            if (cells.any { it.isNotBlank() }) body.append("<p>").append(cells.joinToString(" | ")).append("</p>")
                        }
                        "p:pic" -> {
                            val target = slideRels[e.getElementsByTag("a:blip").firstOrNull()?.attr("r:embed")] ?: return
                            val name = images.getOrPut(target) {
                                val b = bytes(target)
                                if (b == null || total + b.size > MAX_IMAGES) null
                                else book.image(b)?.also { total += b.size }
                            }
                            if (name != null) body.append("<img src=\"").append(name).append("\"/>")
                        }
                        "mc:AlternateContent" -> e.children().firstOrNull()?.let { walk(it) } // só uma das versões
                        else -> for (c in e.children()) walk(c)
                    }
                }
                slide.getElementsByTag("p:spTree").firstOrNull()?.let { walk(it) }
                book.chapter("<p>— Slide ${n + 1} —</p>$title$body")
            }
        }
    }

    // ------------------------------------------------------------------ PPT (binário)

    private class Rec(val ver: Int, val inst: Int, val type: Int, val start: Int, val end: Int)

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
    private fun i32(b: ByteArray, o: Int) = u16(b, o) or (u16(b, o + 2) shl 16)

    private fun recAt(d: ByteArray, p: Int, limit: Int): Rec? {
        if (p < 0 || p > limit - 8) return null
        val vi = u16(d, p)
        val len = i32(d, p + 4)
        if (len < 0 || len > limit - p - 8) return null
        return Rec(vi and 15, vi shr 4, u16(d, p + 2), p + 8, p + 8 + len)
    }

    private fun children(d: ByteArray, s: Int, e: Int): List<Rec> {
        val out = ArrayList<Rec>()
        var p = s
        while (true) {
            val r = recAt(d, p, e) ?: break
            out.add(r)
            p = r.end
        }
        return out
    }

    private fun find(d: ByteArray, r: Rec, type: Int, depth: Int = 0): Rec? {
        for (c in children(d, r.start, r.end)) {
            if (c.type == type) return c
            if (c.ver == 15 && depth < 12) find(d, c, type, depth + 1)?.let { return it }
        }
        return null
    }

    private fun textOf(d: ByteArray, r: Rec): String =
        if (r.type == 0x0FA0) String(d, r.start, r.end - r.start, Charsets.UTF_16LE)
        else String(d, r.start, r.end - r.start, Charsets.ISO_8859_1)

    private class Text(var kind: Int, var text: String)

    private fun ppt(src: File, book: EpubOut) {
        val data = src.readBytes()
        val cfb = try { DocBook.Cfb(data) } catch (_: Exception) { throw IllegalArgumentException("este arquivo não é uma apresentação válida") }
        val d = requireNotNull(cfb.stream("PowerPoint Document")) { "este arquivo não é uma apresentação válida" }
        val user = cfb.stream("Current User")
        require(user == null || user.size < 16 || i32(user, 12) != 0xF3D1C4DF.toInt()) { "apresentação protegida por senha" }

        // onde está a versão atual de cada objeto (o PowerPoint acrescenta as alterações no fim do arquivo)
        val where = HashMap<Int, Int>()
        var docId = -1
        var edit = if (user != null && user.size >= 20) i32(user, 16) else -1
        val seen = HashSet<Int>()
        while (edit >= 0 && seen.add(edit)) {
            val u = recAt(d, edit, d.size) ?: break
            if (u.type != 0x0FF5 || u.end - u.start < 20) break
            if (docId < 0) docId = i32(d, u.start + 16)
            recAt(d, i32(d, u.start + 12), d.size)?.takeIf { it.type == 0x1772 }?.let { dir ->
                var p = dir.start
                while (p + 4 <= dir.end) {
                    val v = i32(d, p)
                    p += 4
                    var id = v and 0xFFFFF
                    var n = v ushr 20
                    while (n-- > 0 && p + 4 <= dir.end) {
                        where.getOrPut(id++) { i32(d, p) }
                        p += 4
                    }
                }
            }
            val previous = i32(d, u.start + 8)
            edit = if (previous > 0) previous else -1
        }

        val top = children(d, 0, d.size)
        val document = requireNotNull(
            where[docId]?.let { recAt(d, it, d.size) }?.takeIf { it.type == 0x03E8 } ?: top.lastOrNull { it.type == 0x03E8 }
        ) { "apresentação danificada" }

        // lista de slides e os textos da estrutura de tópicos
        val slideIds = ArrayList<Int>()
        val outline = ArrayList<ArrayList<Text>>()
        for (list in children(d, document.start, document.end).filter { it.type == 0x0FF0 && it.inst == 0 }) {
            var kind = 1
            for (r in children(d, list.start, list.end)) when (r.type) {
                0x03F3 -> { slideIds.add(i32(d, r.start)); outline.add(ArrayList()) }
                0x0F9F -> { kind = i32(d, r.start); outline.lastOrNull()?.add(Text(kind, "")) }
                0x0FA0, 0x0FA8 -> outline.lastOrNull()?.lastOrNull()?.text = textOf(d, r)
            }
        }

        // figuras: a tabela do documento diz onde cada uma está no fluxo "Pictures"
        val pictures = cfb.stream("Pictures")
        val store = find(d, document, 0xF001)?.let { s -> children(d, s.start, s.end) } ?: emptyList()
        val names = HashMap<Int, String?>()
        var total = 0
        fun picture(n: Int): String? = names.getOrPut(n) {
            val e = store.getOrNull(n - 1)
            if (pictures == null || e == null || e.type != 0xF007 || e.end - e.start < 36) return@getOrPut null
            val b = recAt(pictures, i32(d, e.start + 28), pictures.size) ?: return@getOrPut null
            val two = when (b.type) {
                0xF01D, 0xF02A -> b.inst == 0x46B || b.inst == 0x6E3
                0xF01E -> b.inst == 0x6E1
                else -> return@getOrPut null // WMF, EMF etc. não são exibidas
            }
            val from = b.start + (if (two) 33 else 17)
            if (from >= b.end || total + (b.end - from) > MAX_IMAGES) return@getOrPut null
            total += b.end - from
            book.image(pictures.copyOfRange(from, b.end))
        }

        val slides = slideIds.map { id -> where[id]?.let { recAt(d, it, d.size) }?.takeIf { it.type == 0x03EE } }
            .ifEmpty { top.filter { it.type == 0x03EE } }
        slides.forEachIndexed { n, slide ->
            val texts = outline.getOrNull(n) ?: ArrayList()
            val title = StringBuilder()
            val body = StringBuilder()
            val used = HashSet<Int>()
            fun add(t: Text) {
                for (line in t.text.split('\r', '\n')) {
                    val h = line.split('\u000B').joinToString("<br/>") { EpubOut.esc(it) }
                    if (line.isBlank()) continue
                    if (t.kind == 0 || t.kind == 6) title.append("<h2>").append(h).append("</h2>")
                    else body.append(if (t.kind == 1) "<p>• " else "<p>").append(h).append("</p>")
                }
            }
            fun walk(r: Rec, depth: Int) {
                if (r.type == 0xF00D) { // caixa de texto de uma forma
                    var kind = 4
                    for (c in children(d, r.start, r.end)) when (c.type) {
                        0x0F9F -> kind = i32(d, c.start)
                        0x0FA0, 0x0FA8 -> add(Text(kind, textOf(d, c)))
                        0x0F9E -> i32(d, c.start).let { i -> texts.getOrNull(i)?.let { if (used.add(i)) add(it) } }
                    }
                } else if (r.type == 0xF00B) { // propriedades da forma: 0x104 é a figura
                    var p = r.start
                    repeat(r.inst) {
                        if (p + 6 <= r.end && u16(d, p) and 0x3FFF == 0x104) {
                            picture(i32(d, p + 2))?.let { name -> body.append("<img src=\"").append(name).append("\"/>") }
                        }
                        p += 6
                    }
                } else if (r.ver == 15 && depth < 16) {
                    for (c in children(d, r.start, r.end)) walk(c, depth + 1)
                }
            }
            if (slide != null) walk(slide, 0)
            // textos da estrutura que nenhuma forma citou
            if (title.isEmpty() && body.isEmpty()) texts.forEachIndexed { i, t -> if (i !in used) add(t) }
            if (slide != null || texts.isNotEmpty()) book.chapter("<p>— Slide ${n + 1} —</p>$title$body")
        }
    }
}
