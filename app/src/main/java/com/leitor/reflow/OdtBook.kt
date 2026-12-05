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
 * alinhamento, listas (com numeração), tabelas simples, links, índice, figuras, notas de rodapé, caixas
 * de texto, comentários e alterações rastreadas, e divide em "páginas" como o DOCX.
 * Formatações extras (Fmt): 6 = comentário (fonte monoespaçada, roxo), 7 = texto inserido (azul sublinhado),
 * 8 = texto apagado (vermelho riscado).
 */
object OdtBook {

    private class St(
        val parent: String?, val bold: Boolean?, val italic: Boolean?, val underline: Boolean?,
        val sizePt: Float?, val align: Int, val breakBefore: Boolean
    )

    /** Resultado da leitura: parágrafos + links + destinos + geometria da página (em pontos). */
    internal class Parsed(
        val paras: List<EpubBook.Para>, val links: List<EpubBook.LinkRef>, val anchors: Map<String, Int>,
        val pageW: Float, val pageH: Float, val mTop: Float, val mBottom: Float, val mLeft: Float, val mRight: Float
    )

    fun load(file: File): EpubBook.Result = ZipFile(file).use {
        val p = parse(it)
        EpubBook.finish(p.paras, p.links, p.anchors, emptyMap())
    }

    /** Lê o ODT (para o Refluxo e para o modo Aproximado). As figuras são lidas do mesmo zip pelo nome. */
    internal fun parse(file: File): Parsed = ZipFile(file).use { parse(it) }

    private fun lengthPt(v: String?): Float? {
        if (v.isNullOrBlank()) return null
        val m = Regex("^\\s*(-?[0-9.]+)\\s*([a-z%]*)\\s*$").find(v) ?: return null
        val n = m.groupValues[1].toFloatOrNull() ?: return null
        return when (m.groupValues[2]) {
            "cm" -> n * 72f / 2.54f
            "mm" -> n * 72f / 25.4f
            "in" -> n * 72f
            "pt", "" -> n
            "pc" -> n * 12f
            else -> null
        }
    }

    private fun parse(zip: ZipFile): Parsed {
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
        val stylesDoc = read("styles.xml")?.let { Jsoup.parse(it, "", Parser.xmlParser()) }
        stylesDoc?.let { readStyles(it) }
        readStyles(contentDoc)

        // estilos de lista: nome -> nível -> (numerado?, formato, prefixo, sufixo, início, marcador)
        class Ls(val number: Boolean, val fmt: String, val prefix: String, val suffix: String, val start: Int, val bullet: String)
        val listStyles = HashMap<String, HashMap<Int, Ls>>()
        fun readListStyles(doc: org.jsoup.nodes.Document) {
            for (ls in doc.getElementsByTag("text:list-style")) {
                val name = ls.attr("text:name")
                if (name.isEmpty()) continue
                val lv = HashMap<Int, Ls>()
                for (c in ls.children()) {
                    val level = c.attr("text:level").toIntOrNull() ?: continue
                    when (c.tagName()) {
                        "text:list-level-style-number" -> lv[level] = Ls(
                            true, c.attr("style:num-format"), c.attr("style:num-prefix"),
                            if (c.hasAttr("style:num-suffix")) c.attr("style:num-suffix") else ".",
                            c.attr("text:start-value").toIntOrNull() ?: 1, ""
                        )
                        "text:list-level-style-bullet" ->
                            lv[level] = Ls(false, "", "", "", 1, c.attr("text:bullet-char").ifEmpty { "•" })
                    }
                }
                listStyles[name] = lv
            }
        }
        stylesDoc?.let { readListStyles(it) }
        readListStyles(contentDoc)

        fun roman(n0: Int, upper: Boolean): String {
            var n = n0.coerceIn(1, 3999)
            val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
            val s = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
            val sb = StringBuilder()
            for (i in v.indices) while (n >= v[i]) { sb.append(s[i]); n -= v[i] }
            return if (upper) sb.toString() else sb.toString().lowercase()
        }
        fun letters(n0: Int, upper: Boolean): String {
            var n = n0.coerceAtLeast(1)
            val sb = StringBuilder()
            while (n > 0) { n--; sb.insert(0, ('a' + n % 26)); n /= 26 }
            return if (upper) sb.toString().uppercase() else sb.toString()
        }
        fun markerFor(style: String?, level: Int, n: Int): String {
            val l = style?.let { listStyles[it]?.get(level) } ?: return "•"
            if (!l.number) return l.bullet.ifEmpty { "•" }
            val num = when (l.fmt) {
                "a" -> letters(n, false)
                "A" -> letters(n, true)
                "i" -> roman(n, false)
                "I" -> roman(n, true)
                "" -> return "•"
                else -> n.toString()
            }
            return l.prefix + num + l.suffix
        }

        // alterações rastreadas: id -> (é remoção?, texto apagado)
        val changeDeleted = HashMap<String, String>()
        val changeInsert = HashSet<String>()
        fun plain(el: Element, out: StringBuilder) {
            for (n in el.childNodes()) {
                if (n is TextNode) {
                    out.append(n.wholeText.replace(Regex("\\s+"), " "))
                } else if (n is Element) {
                    when (n.tagName()) {
                        "text:s" -> out.append(" ".repeat((n.attr("text:c").toIntOrNull() ?: 1).coerceIn(1, 40)))
                        "text:tab" -> out.append('\t')
                        "text:line-break" -> out.append('\n')
                        "text:p", "text:h" -> {
                            if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
                            plain(n, out)
                        }
                        "text:note-citation", "office:annotation", "office:change-info", "dc:creator", "dc:date" -> {}
                        else -> plain(n, out)
                    }
                }
            }
        }
        fun plainText(el: Element): String {
            val o = StringBuilder()
            plain(el, o)
            return o.toString().replace(Regex("[ \\t]+"), " ").replace(Regex(" ?\\n ?"), "\n").trim()
        }
        for (cr in contentDoc.getElementsByTag("text:changed-region")) {
            val id = cr.attr("text:id")
            if (id.isEmpty()) continue
            val del = cr.getElementsByTag("text:deletion").firstOrNull()
            if (del != null) changeDeleted[id] = plainText(del) else if (cr.getElementsByTag("text:insertion").isNotEmpty()) changeInsert.add(id)
        }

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
        class Blk(val text: String, val kind: Int, val value: Float, val extraItalic: Boolean = false)
        val pendingBlocks = ArrayList<Blk>() // notas, caixas de texto, comentários e texto apagado: vão logo após o parágrafo
        var forceBreak = false
        var noteN = 0
        var commentN = 0
        var insStart = -1 // alteração rastreada (inserção) em andamento: -1 nenhuma; -2 vem de parágrafos anteriores; >=0 começou aqui
        var bodyStartPos = 0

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
            for (b in pendingBlocks) {
                val f = ArrayList<Fmt>()
                f.add(Fmt(0, b.text.length, b.kind, b.value))
                if (b.extraItalic) f.add(Fmt(0, b.text.length, 1))
                paras.add(EpubBook.Para(b.text, emptyList(), false, null, f))
            }
            pendingBlocks.clear()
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
                "draw:frame" -> {
                    collectImages(n)
                    val tb = n.getElementsByTag("draw:text-box").firstOrNull()
                    if (tb != null) {
                        val t = plainText(tb)
                        if (t.isNotEmpty()) pendingBlocks.add(Blk("▣ $t", 1, 1f))
                    }
                }
                "text:note" -> {
                    noteN++
                    val label = n.getElementsByTag("text:note-citation").firstOrNull()?.text()?.trim().orEmpty().ifEmpty { noteN.toString() }
                    val body = n.getElementsByTag("text:note-body").firstOrNull()
                    val s0 = sb.length
                    sb.append("[").append(label).append("]")
                    fmts.add(Fmt(s0, sb.length, 3, 0.8f))
                    val t = if (body != null) plainText(body) else ""
                    if (t.isNotEmpty()) pendingBlocks.add(Blk("[$label] $t", 3, 0.85f))
                }
                "office:annotation" -> {
                    commentN++
                    val who = n.getElementsByTag("dc:creator").firstOrNull()?.text()?.trim().orEmpty()
                    val t = plainText(n)
                    val s0 = sb.length
                    sb.append("[C").append(commentN).append("]")
                    fmts.add(Fmt(s0, sb.length, 6))
                    if (t.isNotEmpty()) {
                        pendingBlocks.add(Blk("[C$commentN] Comentário" + (if (who.isNotEmpty()) " ($who)" else "") + ": " + t, 6, 0.9f))
                    }
                }
                "text:change-start" -> {
                    if (changeInsert.contains(n.attr("text:change-id"))) insStart = sb.length
                }
                "text:change-end" -> {
                    if (changeInsert.contains(n.attr("text:change-id"))) {
                        val from = if (insStart >= 0) insStart else if (insStart == -2) bodyStartPos else -1
                        if (from in 0 until sb.length) fmts.add(Fmt(from, sb.length, 7))
                        insStart = -1
                    }
                }
                "text:change" -> {
                    val d = changeDeleted[n.attr("text:change-id")]
                    if (!d.isNullOrEmpty()) {
                        val s0 = sb.length
                        sb.append(d.replace('\n', ' '))
                        fmts.add(Fmt(s0, sb.length, 8))
                    }
                }
                "text:tracked-changes", "text:note-body", "text:soft-page-break" -> {}
                else -> for (c in n.childNodes()) appendInline(c)
            }
        }

        fun appendParagraph(p: Element, indent: Int, marker: String?) {
            val c = chain(p.attr("text:style-name"))
            val start = sb.length
            if (pick(c) { if (it.breakBefore) true else null } == true) forceBreak = true
            if (marker != null) sb.append("    ".repeat(indent.coerceIn(0, 4))).append(marker).append(' ')
            else if (indent > 0) sb.append("    ".repeat(indent.coerceIn(0, 4)).plus("  "))
            val bodyStart = sb.length
            bodyStartPos = bodyStart
            for (n in p.childNodes()) appendInline(n)
            val end = sb.length
            if (insStart == -2 && end > bodyStart) fmts.add(Fmt(bodyStart, end, 7))
            else if (insStart >= 0 && end > insStart) {
                fmts.add(Fmt(insStart, end, 7))
                insStart = -2
            } else if (insStart >= 0) insStart = -2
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

        fun walkList(l: Element, depth: Int, inherited: String?, walkBlocksRef: (Element, Int) -> Unit) {
            val sname = l.attr("text:style-name").ifEmpty { null } ?: inherited
            var n = (sname?.let { listStyles[it]?.get(depth)?.start } ?: 1) - 1
            for (item in l.children()) {
                val tag = item.tagName()
                if (tag != "text:list-item" && tag != "text:list-header") continue
                val header = tag == "text:list-header"
                if (!header) n++
                item.attr("text:start-value").toIntOrNull()?.let { n = it }
                var first = true
                for (c in item.children()) {
                    when (c.tagName()) {
                        "text:p", "text:h" -> {
                            appendParagraph(c, depth - 1, if (first && !header) markerFor(sname, depth, n) else null)
                            flushPara()
                            first = false
                        }
                        "text:list" -> walkList(c, depth + 1, sname, walkBlocksRef)
                        else -> walkBlocksRef(c, depth)
                    }
                }
            }
        }

        fun walkBlocks(parent: Element, depth: Int) {
            for (c in parent.children()) {
                when (c.tagName()) {
                    "text:p", "text:h" -> {
                        appendParagraph(c, 0, null)
                        flushPara()
                    }
                    "text:list" -> walkList(c, 1, null) { e, d -> walkBlocks(e, d) }
                    "text:change-start" -> if (changeInsert.contains(c.attr("text:change-id"))) insStart = -2
                    "text:change-end" -> if (changeInsert.contains(c.attr("text:change-id"))) insStart = -1
                    "text:change" -> {
                        val d = changeDeleted[c.attr("text:change-id")]
                        if (!d.isNullOrEmpty()) {
                            pendingBlocks.add(Blk(d, 8, 1f))
                            flushPara()
                        }
                    }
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
                                    appendParagraph(cp, 0, null)
                                }
                            }
                            flushPara()
                        }
                    }
                    "text:section", "text:table-of-content", "text:index-body", "text:index-title",
                    "text:alphabetical-index", "text:bibliography" -> walkBlocks(c, depth)
                    "draw:frame" -> {
                        collectImages(c)
                        c.getElementsByTag("draw:text-box").firstOrNull()?.let {
                            val t = plainText(it)
                            if (t.isNotEmpty()) pendingBlocks.add(Blk("▣ $t", 1, 1f))
                        }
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
        // geometria da página (primeiro layout de página do documento)
        val pl = stylesDoc?.getElementsByTag("style:page-layout-properties")?.firstOrNull()
            ?: contentDoc.getElementsByTag("style:page-layout-properties").firstOrNull()
        fun g(n: String, d: Float) = lengthPt(pl?.attr(n)) ?: d
        val pw = g("fo:page-width", 595.3f).coerceIn(100f, 3000f)
        val ph = g("fo:page-height", 841.9f).coerceIn(100f, 4000f)
        val m0 = g("fo:margin", 56.7f)
        var ml = g("fo:margin-left", m0)
        var mr = g("fo:margin-right", m0)
        var mt = g("fo:margin-top", m0)
        var mb = g("fo:margin-bottom", m0)
        if (ml + mr > pw * 0.6f) { ml = 56.7f; mr = 56.7f }
        if (mt + mb > ph * 0.6f) { mt = 56.7f; mb = 56.7f }
        return Parsed(paras, links, anchors, pw, ph, mt, mb, ml, mr)
    }
}
