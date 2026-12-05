package com.leitor.reflow

import android.graphics.BitmapFactory
import com.leitor.reflow.EpubBook.Fmt
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.File
import java.util.zip.ZipFile

/**
 * Leitor de ODT (OpenDocument Texto): lê o texto, negrito, itálico, sublinhado, tamanho, títulos,
 * alinhamento, listas, tabelas simples, links, índice e figuras, e divide em "páginas" como o DOCX.
 */
object OdtBook {

    private class St(
        val parent: String?, val bold: Boolean?, val italic: Boolean?, val underline: Boolean?,
        val sizePt: Float?, val align: Int, val breakBefore: Boolean
    )

    fun load(file: File): EpubBook.Result = ZipFile(file).use { load(it) }

    private fun load(zip: ZipFile): EpubBook.Result {
        fun read(name: String): String? {
            val e = zip.getEntry(name) ?: return null
            return EpubBook.str(zip.getInputStream(e).use { it.readBytes() })
        }

        val contentXml = read("content.xml") ?: throw IllegalArgumentException("ODT sem texto")
        val contentDoc = Jsoup.parse(contentXml, "", Parser.xmlParser())

        // estilos (nomeados e automáticos)
        val styles = HashMap<String, St>()
        fun readStyles(doc: org.jsoup.nodes.Document) {
            for (s in doc.getElementsByTag("style:style")) {
                val name = s.attr("style:name")
                if (name.isEmpty()) continue
                val tp = s.getElementsByTag("style:text-properties").firstOrNull()
                val pp = s.getElementsByTag("style:paragraph-properties").firstOrNull()
                val fw = tp?.attr("fo:font-weight") ?: ""
                val fs = tp?.attr("fo:font-style") ?: ""
                val ul = tp?.attr("style:text-underline-style") ?: ""
                val size = tp?.attr("fo:font-size")?.takeIf { it.endsWith("pt") }?.removeSuffix("pt")?.toFloatOrNull()
                val al = when (pp?.attr("fo:text-align")) {
                    "center" -> 4
                    "end", "right" -> 5
                    else -> -1
                }
                styles[name] = St(
                    s.attr("style:parent-style-name").ifEmpty { null },
                    if (fw.isEmpty()) null else (fw == "bold" || (fw.toIntOrNull() ?: 0) >= 600),
                    if (fs.isEmpty()) null else (fs == "italic" || fs == "oblique"),
                    if (ul.isEmpty()) null else ul != "none",
                    size, al, pp?.attr("fo:break-before") == "page"
                )
            }
        }
        read("styles.xml")?.let { readStyles(Jsoup.parse(it, "", Parser.xmlParser())) }
        readStyles(contentDoc)

        fun chain(name: String?): List<St> {
            val out = ArrayList<St>()
            var n = name
            var guard = 0
            while (n != null && guard++ < 8) {
                val s = styles[n] ?: break
                out.add(s)
                n = s.parent
            }
            return out
        }
        // o estilo mais específico vale; senão o do pai
        fun <T> pick(c: List<St>, f: (St) -> T?): T? {
            for (s in c) f(s)?.let { return it }
            return null
        }

        val imgCache = HashMap<String, String?>()
        fun imageEntry(href: String): String? {
            if (href.isEmpty() || href.startsWith("http")) return null
            val path = EpubBook.decode(href)
            return imgCache.getOrPut(path) {
                val e = zip.getEntry(path)
                if (e == null) {
                    null
                } else {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    try {
                        zip.getInputStream(e).use { BitmapFactory.decodeStream(it, null, o) }
                    } catch (_: Throwable) {
                    }
                    if (o.outWidth < 80 || o.outHeight < 80) null else e.name
                }
            }
        }

        val paras = ArrayList<EpubBook.Para>()
        val links = ArrayList<EpubBook.LinkRef>()
        val anchors = HashMap<String, Int>()

        val sb = StringBuilder()
        var fmts = ArrayList<Fmt>()
        var spans = ArrayList<Reflow.Span>()
        val pendingImages = ArrayList<String>()
        var forceBreak = false

        fun flushPara() {
            var end = sb.length
            while (end > 0 && sb[end - 1].isWhitespace()) end--
            if (end > 0) {
                val text = sb.substring(0, end)
                val kf = ArrayList<Fmt>()
                for (f in fmts) {
                    val e = minOf(f.end, end)
                    if (f.start in 0 until e) kf.add(Fmt(f.start, e, f.kind, f.value))
                }
                val ks = ArrayList<Reflow.Span>()
                for (s in spans) {
                    val e = minOf(s.end, end)
                    if (s.start in 0 until e) ks.add(Reflow.Span(s.start, e, s.id))
                }
                paras.add(EpubBook.Para(text, ks, forceBreak, null, kf))
                forceBreak = false
            }
            for (img in pendingImages) {
                paras.add(EpubBook.Para("", emptyList(), false, img))
                forceBreak = false
            }
            pendingImages.clear()
            sb.setLength(0)
            fmts = ArrayList()
            spans = ArrayList()
        }

        fun addTextFmt(c: List<St>, start: Int, end: Int) {
            if (end <= start || c.isEmpty()) return
            if (pick(c) { it.bold } == true) fmts.add(Fmt(start, end, 0))
            if (pick(c) { it.italic } == true) fmts.add(Fmt(start, end, 1))
            if (pick(c) { it.underline } == true) fmts.add(Fmt(start, end, 2))
            val sz = pick(c) { it.sizePt }
            if (sz != null && sz > 0f) {
                val scale = (sz / 12f).coerceIn(0.6f, 2.5f)
                if (scale < 0.88f || scale > 1.12f) fmts.add(Fmt(start, end, 3, scale))
            }
        }

        fun collectImages(frame: Element) {
            for (im in frame.getElementsByTag("draw:image")) imageEntry(im.attr("xlink:href"))?.let { pendingImages.add(it) }
        }

        fun appendInline(n: Node) {
            if (n is TextNode) {
                var t = n.wholeText.replace(Regex("\\s+"), " ")
                if (sb.isEmpty() || sb.last() == ' ' || sb.last() == '\n' || sb.last() == '\t') t = t.trimStart()
                sb.append(t)
                return
            }
            if (n !is Element) return
            when (n.tagName()) {
                "text:s" -> sb.append(" ".repeat((n.attr("text:c").toIntOrNull() ?: 1).coerceIn(1, 40)))
                "text:tab" -> sb.append('\t')
                "text:line-break" -> sb.append('\n')
                "text:span" -> {
                    val start = sb.length
                    for (c in n.childNodes()) appendInline(c)
                    addTextFmt(chain(n.attr("text:style-name")), start, sb.length)
                }
                "text:a" -> {
                    val start = sb.length
                    for (c in n.childNodes()) appendInline(c)
                    val end = sb.length
                    val href = n.attr("xlink:href")
                    val ref = when {
                        href.startsWith("#") -> EpubBook.LinkRef("", href.substring(1), null)
                        href.isNotEmpty() -> EpubBook.LinkRef("", "", href)
                        else -> null
                    }
                    if (ref != null && end > start) {
                        links.add(ref)
                        spans.add(Reflow.Span(start, end, links.size - 1))
                    }
                }
                "text:bookmark", "text:bookmark-start" -> {
                    val nm = n.attr("text:name")
                    if (nm.isNotEmpty()) anchors["#$nm"] = paras.size
                }
                "draw:frame" -> collectImages(n)
                "text:note" -> {
                    n.getElementsByTag("text:note-citation").firstOrNull()?.let { sb.append(it.text()) }
                }
                "office:annotation", "text:tracked-changes", "text:note-body", "text:soft-page-break" -> {}
                else -> for (c in n.childNodes()) appendInline(c)
            }
        }

        fun appendParagraph(p: Element, depth: Int) {
            val c = chain(p.attr("text:style-name"))
            val start = sb.length
            if (pick(c) { if (it.breakBefore) true else null } == true) forceBreak = true
            if (depth > 0) sb.append("    ".repeat((depth - 1).coerceIn(0, 4))).append("• ")
            val bodyStart = sb.length
            for (n in p.childNodes()) appendInline(n)
            val end = sb.length
            if (end <= bodyStart) {
                sb.setLength(start) // item de lista vazio: sem o marcador
                return
            }
            val level = if (p.tagName() == "text:h") (p.attr("text:outline-level").toIntOrNull() ?: 1) else 0
            val isTitle = p.attr("text:style-name").lowercase().let { it == "title" || it == "subtitle" }
            if (level > 0 || isTitle) {
                val scale = when {
                    isTitle -> 1.6f
                    level == 1 -> 1.5f
                    level == 2 -> 1.3f
                    level == 3 -> 1.15f
                    else -> 1.1f
                }
                fmts.add(Fmt(start, end, 0))
                fmts.add(Fmt(start, end, 3, scale))
            } else {
                addTextFmt(c, bodyStart, end)
            }
            val al = pick(c) { if (it.align >= 0) it.align else null }
            if (al != null) fmts.add(Fmt(start, end, al))
        }

        fun walkBlocks(parent: Element, depth: Int) {
            for (c in parent.children()) {
                when (c.tagName()) {
                    "text:p", "text:h" -> {
                        appendParagraph(c, depth)
                        flushPara()
                    }
                    "text:list" -> walkBlocks(c, depth + 1)
                    "text:list-item", "text:list-header" -> walkBlocks(c, depth)
                    "table:table" -> {
                        for (tr in c.getElementsByTag("table:table-row")) {
                            var firstCell = true
                            for (tc in tr.children().filter { it.tagName() == "table:table-cell" }) {
                                if (!firstCell && sb.isNotEmpty()) sb.append("  |  ")
                                firstCell = false
                                var firstP = true
                                for (cp in tc.getElementsByTag("text:p")) {
                                    if (!firstP && sb.isNotEmpty() && !sb[sb.length - 1].isWhitespace()) sb.append(' ')
                                    firstP = false
                                    appendParagraph(cp, 0)
                                }
                            }
                            flushPara()
                        }
                    }
                    "text:section", "text:table-of-content", "text:index-body", "text:index-title",
                    "text:alphabetical-index", "text:bibliography" -> walkBlocks(c, depth)
                    "draw:frame" -> {
                        collectImages(c)
                        flushPara()
                    }
                    "text:bookmark", "text:bookmark-start" -> {
                        val nm = c.attr("text:name")
                        if (nm.isNotEmpty()) anchors["#$nm"] = paras.size
                    }
                }
            }
        }

        val body = contentDoc.getElementsByTag("office:text").firstOrNull()
            ?: throw IllegalArgumentException("ODT sem texto")
        walkBlocks(body, 0)
        flushPara()
        return EpubBook.finish(paras, links, anchors, emptyMap())
    }
}
