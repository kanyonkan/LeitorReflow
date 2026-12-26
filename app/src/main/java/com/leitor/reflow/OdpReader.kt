package com.leitor.reflow

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.util.zip.ZipFile

/** Lê uma apresentação .odp (LibreOffice Impress) para o modelo de slides. */
internal class OdpReader(private val zip: ZipFile) {

    private val styles = HashMap<String, Element>() // "família/nome" -> style:style
    private val named = HashMap<String, Element>() // listas, leiautes, degradês, imagens de fundo

    private fun bytes(path: String): ByteArray? {
        val e = zip.getEntry(path.removePrefix("./")) ?: return null
        return zip.getInputStream(e).use { EpubOut.readLimited(it, 32 * 1024 * 1024) }
    }

    private fun xml(path: String): Element? =
        bytes(path)?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }

    private fun index(root: Element) {
        for (e in root.allElements) when (e.tagName()) {
            "style:style" -> styles[e.attr("style:family") + "/" + e.attr("style:name")] = e
            "style:default-style" -> styles[e.attr("style:family") + "/"] = e
            "text:list-style", "style:page-layout" -> named[e.attr("style:name")] = e
            "draw:gradient", "draw:fill-image", "draw:stroke-dash" -> named[e.attr("draw:name")] = e
        }
    }

    private fun length(s: String): Float {
        val v = s.takeWhile { it.isDigit() || it == '.' || it == '-' }.toFloatOrNull() ?: return 0f
        return when {
            s.endsWith("cm") -> v * 72 / 2.54f
            s.endsWith("mm") -> v * 72 / 25.4f
            s.endsWith("in") -> v * 72
            s.endsWith("pt") -> v
            s.endsWith("px") -> v * 0.75f
            else -> v
        }
    }

    /** O estilo e os pais dele, do mais específico ao mais geral. */
    private fun chain(family: String, name: String): List<Element> {
        val out = ArrayList<Element>()
        var n = name
        while (n.isNotEmpty() && out.size < 16) {
            val s = styles["$family/$n"] ?: break
            out.add(s)
            n = s.attr("style:parent-style-name")
        }
        return out
    }

    private fun prop(chain: List<Element>, section: String, name: String): String? {
        for (s in chain) for (c in s.children()) if (c.tagName() == section && c.hasAttr(name)) return c.attr(name)
        return null
    }

    private fun color(s: String?): Int? =
        s?.removePrefix("#")?.toIntOrNull(16)?.let { 0xFF000000.toInt() or it }

    private fun fill(chain: List<Element>, section: String): Fill? = when (prop(chain, section, "draw:fill")) {
        "solid" -> color(prop(chain, section, "draw:fill-color") ?: "#99ccff")?.let { Fill(it) }
        "gradient" -> named[prop(chain, section, "draw:fill-gradient-name")]?.let {
            val a = color(it.attr("draw:start-color")) ?: -1
            val b = color(it.attr("draw:end-color")) ?: -1
            Fill(a, b)
        }
        else -> null
    }

    /** Tamanho "natural" da figura em pontos (pela resolução gravada nela; sem isso, 96 pontos por polegada). */
    private fun naturalSize(b: ByteArray): Pair<Float, Float>? {
        fun at(i: Int) = if (i >= 0 && i < b.size) b[i].toInt() and 255 else 0
        fun be16(i: Int) = (at(i) shl 8) or at(i + 1)
        fun be32(i: Int) = (be16(i) shl 16) or be16(i + 2)
        var w = 0
        var h = 0
        var dx = 96f
        var dy = 96f
        if (at(0) == 0x89 && at(1) == 0x50) { // PNG
            var p = 8
            while (p + 12 <= b.size) {
                val len = be32(p)
                if (len < 0 || len > b.size) break
                val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
                if (type == "IHDR") { w = be32(p + 8); h = be32(p + 12) }
                if (type == "pHYs" && at(p + 16) == 1) { dx = be32(p + 8) * 0.0254f; dy = be32(p + 12) * 0.0254f }
                if (type == "IDAT") break
                p += 12 + len
            }
        } else if (at(0) == 0xFF && at(1) == 0xD8) { // JPEG
            var p = 2
            while (p + 9 <= b.size && at(p) == 0xFF) {
                val marker = at(p + 1)
                val len = be16(p + 2)
                if (marker == 0xE0 && at(p + 4) == 'J'.code && at(p + 11) > 0) {
                    val unit = if (at(p + 11) == 2) 2.54f else 1f
                    dx = be16(p + 12) * unit
                    dy = be16(p + 14) * unit
                }
                if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                    h = be16(p + 5)
                    w = be16(p + 7)
                    break
                }
                p += 2 + len
            }
        }
        if (w <= 0 || h <= 0) return null
        if (dx < 10f) dx = 96f
        if (dy < 10f) dy = 96f
        return w * 72f / dx to h * 72f / dy
    }

    /** Recorte "rect(cima, direita, baixo, esquerda)", medido no tamanho natural da figura. */
    private fun cropped(href: String, clip: String?): Picture {
        if (clip == null || !clip.startsWith("rect(")) return Picture(href)
        val v = clip.removePrefix("rect(").removeSuffix(")").split(',', ' ').filter { it.isNotBlank() }.map { length(it.trim()) }
        if (v.size != 4 || v.all { it == 0f }) return Picture(href)
        val (w, h) = bytes(href)?.let { naturalSize(it) } ?: return Picture(href)
        return Picture(href, v[3] / w, v[0] / h, v[1] / w, v[2] / h)
    }

    private val pathToken = Regex("[A-Za-z]|[^\\sA-Za-z]+")

    /** Desenho livre só com números (M, L, C, Z): vira "path …" em frações da caixa; senão, null. */
    private fun freeform(g: Element): String? {
        val d = g.attr("draw:enhanced-path")
        if (d.isEmpty() || d.contains('?') || d.contains('$')) return null
        val box = g.attr("drawooo:sub-view-size").ifEmpty { g.attr("svg:viewBox").split(' ').takeLast(2).joinToString(" ") }
            .split(' ').mapNotNull { it.toFloatOrNull() }
        if (box.size < 2 || box[0] <= 0f || box[1] <= 0f) return null
        val out = StringBuilder("path")
        var command = ""
        val numbers = ArrayList<Float>()
        for (m in pathToken.findAll(d)) {
            val t = m.value
            if (t[0].isLetter()) {
                if (numbers.isNotEmpty()) return null
                command = t
                if (t == "Z") out.append(" Z") else if (t !in listOf("M", "L", "C", "N", "F", "S")) return null
                continue
            }
            numbers.add(t.toFloatOrNull() ?: return null)
            val need = if (command == "C") 6 else 2
            if (numbers.size == need) {
                out.append(' ').append(command)
                numbers.forEachIndexed { i, n -> out.append(' ').append(n / box[i % 2]) }
                numbers.clear()
                if (command == "M") command = "L" // pontos seguintes ligam por linha
            }
        }
        return if (out.length > 4) out.toString() else null
    }

    private fun fillPicture(chain: List<Element>, section: String): Picture? {
        if (prop(chain, section, "draw:fill") != "bitmap") return null
        val image = named[prop(chain, section, "draw:fill-image-name")] ?: return null
        return Picture(image.attr("xlink:href"))
    }

    // ------------------------------------------------------------------ texto

    private class Ctx(val frame: List<Element>, val outline: String, val number: Int)

    private fun textStyle(chain: List<Element>): Style {
        fun p(n: String) = prop(chain, "style:text-properties", n)
        val sz = p("fo:font-size")
        val size = if (sz == null || sz.endsWith("%")) 18f else length(sz)
        return Style(
            size, p("fo:font-weight") == "bold", p("fo:font-style") == "italic",
            (p("style:text-underline-style") ?: "none") != "none", color(p("fo:color")) ?: 0xFF000000.toInt()
        )
    }

    private fun runs(n: Node, chain: List<Element>, c: Ctx, out: ArrayList<Run>) {
        if (n is TextNode) {
            val t = n.wholeText.replace('\n', ' ')
            if (t.isNotEmpty()) out.add(Run(t, textStyle(chain)))
            return
        }
        if (n !is Element) return
        when (n.tagName()) {
            "text:span" -> {
                val own = chain("text", n.attr("text:style-name")) + chain
                for (k in n.childNodes()) runs(k, own, c, out)
            }
            "text:line-break" -> out.add(Run("\n", textStyle(chain)))
            "text:s" -> out.add(Run(" ".repeat((n.attr("text:c").toIntOrNull() ?: 1).coerceIn(1, 200)), textStyle(chain)))
            "text:tab" -> out.add(Run("    ", textStyle(chain)))
            "text:page-number" -> out.add(Run(c.number.toString(), textStyle(chain)))
            "office:annotation" -> {}
            else -> for (k in n.childNodes()) runs(k, chain, c, out)
        }
    }

    private fun paragraph(p: Element, level: Int, listStyle: String, bulleted: Boolean, c: Ctx, counter: IntArray): Para {
        val own = chain("paragraph", p.attr("text:style-name"))
        // nos tópicos, cada nível usa o seu estilo de apresentação (…outline1, …outline2)
        val outline = if (c.outline.isNotEmpty() && level > 0)
            chain("presentation", c.outline.dropLast(1) + level.coerceIn(1, 9)) else emptyList()
        val all = own + outline + c.frame
        val runs = ArrayList<Run>()
        for (k in p.childNodes()) runs(k, all, c, runs)
        val size = runs.firstOrNull()?.style?.size ?: textStyle(all).size
        var bullet: String? = null
        var marL = length(prop(all, "style:paragraph-properties", "fo:margin-left") ?: "0")
        var indent = length(prop(all, "style:paragraph-properties", "fo:text-indent") ?: "0")
        if (level > 0) {
            var list = named[listStyle]
            if (list == null) list = c.frame.firstNotNullOfOrNull { s ->
                s.children().firstOrNull { it.tagName() == "style:graphic-properties" }
                    ?.children()?.firstOrNull { it.tagName() == "text:list-style" }
            }
            val def = list?.children()?.firstOrNull { it.attr("text:level") == level.toString() }
            val lp = def?.getElementsByTag("style:list-level-properties")?.first()
            marL = length(lp?.attr("text:space-before") ?: "") + length(lp?.attr("text:min-label-width") ?: "")
            indent = -length(lp?.attr("text:min-label-width") ?: "")
            if (marL == 0f) { marL = 18f * level; indent = -18f }
            if (bulleted && runs.any { it.text.isNotBlank() }) bullet =
                if (def?.tagName() == "text:list-level-style-number") "${++counter[0]}." else safeBullet(def?.attr("text:bullet-char") ?: "•")
        }
        fun gap(n: String) = prop(all, "style:paragraph-properties", n)?.takeIf { !it.endsWith("%") }?.let { length(it) } ?: 0f
        val lh = prop(all, "style:paragraph-properties", "fo:line-height")
        return Para(
            runs,
            when (prop(all, "style:paragraph-properties", "fo:text-align")) { "center" -> 1; "end", "right" -> 2; else -> 0 },
            marL, indent, bullet, gap("fo:margin-top"), gap("fo:margin-bottom"),
            if (lh != null && lh.endsWith("%")) (lh.dropLast(1).toFloatOrNull() ?: 100f) / 100f else 1f, size
        )
    }

    private fun paragraphs(e: Element, level: Int, listStyle: String, c: Ctx, out: ArrayList<Para>, counter: IntArray) {
        for (k in e.children()) when (k.tagName()) {
            "text:p", "text:h" -> out.add(paragraph(k, level, listStyle, level > 0 && e.tagName() == "text:list-item", c, counter))
            "text:list" -> paragraphs(k, level + 1, k.attr("text:style-name").ifEmpty { listStyle }, c, out, counter)
            "text:list-item", "text:list-header" -> paragraphs(k, level, listStyle, c, out, counter)
        }
    }

    private fun body(e: Element, chain: List<Element>, ctx: Ctx): TextBody? {
        val out = ArrayList<Para>()
        paragraphs(e, 0, "", ctx, out, IntArray(1))
        if (out.isEmpty()) return null
        fun pad(n: String, d: Float) = prop(chain, "style:graphic-properties", n)?.let { length(it) } ?: d
        return TextBody(
            out, pad("fo:padding-left", 7.2f), pad("fo:padding-top", 3.6f), pad("fo:padding-right", 7.2f), pad("fo:padding-bottom", 3.6f),
            when (prop(chain, "style:graphic-properties", "draw:textarea-vertical-align")) { "middle" -> 1; "bottom" -> 2; else -> 0 },
            1f, prop(chain, "style:graphic-properties", "fo:wrap-option") != "no-wrap",
            // o LibreOffice só reduz a letra quando isto está marcado; senão o texto passa da caixa
            prop(chain, "style:graphic-properties", "style:shrink-to-fit") == "true" ||
                prop(chain, "style:graphic-properties", "draw:fit-to-size") == "true"
        )
    }

    // ------------------------------------------------------------------ formas

    private val rotate = Regex("rotate\\s*\\(\\s*(-?[\\d.eE-]+)\\s*\\)")
    private val translate = Regex("translate\\s*\\(\\s*(\\S+)\\s+([^\\s)]+)\\s*\\)")

    private fun walk(e: Element, number: Int, master: Boolean, out: ArrayList<Shape>) {
        val tag = e.tagName()
        if (tag == "draw:g") {
            for (k in e.children()) walk(k, number, master, out)
            return
        }
        if (tag !in setOf("draw:frame", "draw:custom-shape", "draw:rect", "draw:ellipse", "draw:circle", "draw:line",
                "draw:connector", "draw:path", "draw:polygon")) return
        // no mestre, as caixas de título, tópicos, data etc. são só modelos
        if (master && e.hasAttr("presentation:class")) return
        if (e.attr("presentation:placeholder") == "true") return

        val presName = e.attr("presentation:style-name")
        val st = if (presName.isNotEmpty()) chain("presentation", presName) else chain("graphic", e.attr("draw:style-name"))
        val all = st + chain("paragraph", e.attr("draw:text-style-name")) + listOfNotNull(styles["graphic/"])
        val outline = presName.let { n ->
            val base = st.firstOrNull { it.attr("style:name").contains("outline") } ?: st.getOrNull(1)
            val b = base?.attr("style:name") ?: n
            if (Regex(".*outline\\d$").matches(b)) b else ""
        }
        val ctx = Ctx(all, outline, number)

        var x = length(e.attr("svg:x"))
        var y = length(e.attr("svg:y"))
        var w = length(e.attr("svg:width"))
        var h = length(e.attr("svg:height"))
        var rotation = 0f
        val transform = e.attr("draw:transform")
        if (transform.isNotEmpty()) {
            val t = translate.find(transform)
            val a = rotate.find(transform)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            val tx = t?.let { length(it.groupValues[1]) } ?: 0f
            val ty = t?.let { length(it.groupValues[2]) } ?: 0f
            // no ODF o ângulo é anti-horário, em torno da origem, antes do deslocamento
            val cx = (w / 2 * Math.cos(a) + h / 2 * Math.sin(a)).toFloat() + tx
            val cy = (-w / 2 * Math.sin(a) + h / 2 * Math.cos(a)).toFloat() + ty
            x = cx - w / 2
            y = cy - h / 2
            rotation = (-Math.toDegrees(a)).toFloat()
        }
        var geom = when (tag) {
            "draw:ellipse", "draw:circle" -> "ellipse"
            else -> "rect"
        }
        var flipH = false
        var flipV = false
        if (tag == "draw:line" || tag == "draw:connector") {
            val x1 = length(e.attr("svg:x1")); val y1 = length(e.attr("svg:y1"))
            val x2 = length(e.attr("svg:x2")); val y2 = length(e.attr("svg:y2"))
            x = minOf(x1, x2); y = minOf(y1, y2); w = Math.abs(x2 - x1); h = Math.abs(y2 - y1)
            geom = "line"
            flipH = (x2 < x1) != (y2 < y1)
        }
        e.children().firstOrNull { it.tagName() == "draw:enhanced-geometry" }?.let {
            val type = it.attr("draw:type").removePrefix("ooxml-")
            geom = when {
                type == "ellipse" -> "ellipse"
                type == "round-rectangle" || type == "roundRect" -> "roundRect"
                type == "isosceles-triangle" -> "triangle"
                type == "diamond" -> "diamond"
                type == "right-arrow" || type == "rightArrow" -> "rightArrow"
                type == "left-arrow" || type == "leftArrow" -> "leftArrow"
                else -> "rect"
            }
            flipH = it.attr("draw:mirror-horizontal") == "true"
            flipV = it.attr("draw:mirror-vertical") == "true"
            // conectores do PowerPoint e desenhos livres
            if (type == "mso-spt32" || type == "mso-spt20" || type == "line" || type.contains("onnector")) geom = "line"
            else if (type == "non-primitive") freeform(it)?.let { path -> geom = path }
        }

        val fill = if (geom == "line") null else fill(all, "style:graphic-properties")
        val stroke = prop(all, "style:graphic-properties", "draw:stroke")
        fun g(name: String) = prop(all, "style:graphic-properties", name)
        var dash: FloatArray? = null
        if (stroke == "dash") {
            val def = named[g("draw:stroke-dash")]
            val on = length(def?.attr("draw:dots1-length") ?: "").takeIf { it > 0 } ?: 3f
            val off = length(def?.attr("draw:distance") ?: "").takeIf { it > 0 } ?: 3f
            dash = floatArrayOf(on, off)
        }
        fun dot(end: String): Float {
            val name = g("draw:marker-$end") ?: return 0f
            return if (name.contains("Oval", true) || name.contains("Circle", true))
                length(g("draw:marker-$end-width") ?: "").takeIf { it > 0 } ?: 6f else 0f
        }
        val line = if (stroke == "solid" || stroke == "dash" || (geom == "line" && stroke != "none"))
            color(prop(all, "style:graphic-properties", "svg:stroke-color")) ?: 0xFF000000.toInt() else null
        val width = length(prop(all, "style:graphic-properties", "svg:stroke-width") ?: "").takeIf { it > 0 } ?: 0.75f

        var picture = fillPicture(all, "style:graphic-properties")
        var text: TextBody? = null
        if (tag == "draw:frame") {
            val table = e.children().firstOrNull { it.tagName() == "table:table" }
            if (table != null) {
                table(table, x, y, w, h, number, out)
                return
            }
            val box = e.children().firstOrNull { it.tagName() == "draw:text-box" }
            val images = e.children().toList().filter { it.tagName() == "draw:image" }
            if (box != null) text = body(box, all, ctx)
            else if (images.isNotEmpty()) {
                val good = images.firstOrNull { i ->
                    i.attr("xlink:href").substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp")
                }
                if (good != null) picture = cropped(good.attr("xlink:href"), prop(all, "style:graphic-properties", "fo:clip"))
                else {
                    out.add(placeholderBox(x, y, w, h, if (e.getElementsByTag("draw:object").isEmpty()) "Figura" else "Objeto"))
                    return
                }
            } else {
                out.add(placeholderBox(x, y, w, h, "Objeto"))
                return
            }
        } else text = body(e, all, ctx)
        out.add(Shape(x, y, w, h, geom, fill, line, width, picture, text, rotation, flipH, flipV, dash, dot("start"), dot("end")))
    }

    private fun table(t: Element, left: Float, top: Float, width: Float, height: Float, number: Int, out: ArrayList<Shape>) {
        val cols = ArrayList<Float>()
        val defaults = ArrayList<String>()
        for (col in t.getElementsByTag("table:table-column").toList()) {
            val w = length(prop(chain("table-column", col.attr("table:style-name")), "style:table-column-properties", "style:column-width") ?: "")
            repeat((col.attr("table:number-columns-repeated").toIntOrNull() ?: 1).coerceIn(1, 100)) { cols.add(w); defaults.add(col.attr("table:default-cell-style-name")) }
        }
        val rows = t.getElementsByTag("table:table-row").toList()
        if (cols.isEmpty() || rows.isEmpty()) return
        if (cols.any { it <= 0f }) for (i in cols.indices) cols[i] = width / cols.size
        var y = top
        for (row in rows) {
            val h = length(prop(chain("table-row", row.attr("table:style-name")), "style:table-row-properties", "style:row-height") ?: "")
                .takeIf { it > 0 } ?: (height / rows.size)
            var x = left
            var col = 0
            for (cell in row.children()) {
                if (col >= cols.size) break
                if (cell.tagName() == "table:covered-table-cell") { x += cols[col++]; continue }
                if (cell.tagName() != "table:table-cell") continue
                val span = (cell.attr("table:number-columns-spanned").toIntOrNull() ?: 1).coerceAtLeast(1)
                var w = 0f
                for (k in col until minOf(col + span, cols.size)) w += cols[k]
                // o estilo pode vir da célula, da linha ou da coluna
                val st = chain("table-cell", cell.attr("table:style-name")
                    .ifEmpty { row.attr("table:default-cell-style-name") }
                    .ifEmpty { defaults.getOrNull(col) ?: "" })
                val color = color(prop(st, "loext:graphic-properties", "draw:fill-color"))
                    .takeIf { prop(st, "loext:graphic-properties", "draw:fill") == "solid" }
                val text = body(cell, st, Ctx(st, "", number))
                out.add(Shape(x, y, w, h, fill = color?.let { Fill(it) }, line = 0xFF808080.toInt(), text = text))
                x += cols[col++]
            }
            y += h
        }
    }

    fun read(): Deck {
        val st = xml("styles.xml")
        val content = requireNotNull(xml("content.xml")) { "este arquivo não é uma apresentação válida" }
        if (st != null) index(st)
        index(content)
        if (content.getElementsByTag("draw:page").isEmpty()) {
            val encrypted = xml("META-INF/manifest.xml")?.getElementsByTag("manifest:encryption-data")?.isEmpty() == false
            throw IllegalArgumentException(if (encrypted) "apresentação protegida por senha" else "este arquivo não é uma apresentação válida")
        }
        val masters = st?.getElementsByTag("style:master-page")?.toList()?.associateBy { it.attr("style:name") } ?: emptyMap()
        val pages = content.getElementsByTag("draw:page").toList()
        require(pages.size <= 600) { "apresentação com slides demais" }
        var width = 0f
        var height = 0f
        val slides = ArrayList<Slide>()
        pages.forEachIndexed { i, page ->
            val master = masters[page.attr("draw:master-page-name")]
            if (width == 0f) {
                val pl = named[master?.attr("style:page-layout-name")]?.getElementsByTag("style:page-layout-properties")?.first()
                width = length(pl?.attr("fo:page-width") ?: "")
                height = length(pl?.attr("fo:page-height") ?: "")
            }
            val own = chain("drawing-page", page.attr("draw:style-name"))
            if (prop(own, "style:drawing-page-properties", "presentation:visibility") == "hidden") return@forEachIndexed
            val behind = chain("drawing-page", master?.attr("draw:style-name") ?: "")
            val source = if (prop(own, "style:drawing-page-properties", "draw:fill") != null) own else behind
            val shapes = ArrayList<Shape>()
            if (prop(own, "style:drawing-page-properties", "presentation:background-objects-visible") != "false")
                master?.children()?.forEach { walk(it, i + 1, true, shapes) }
            for (k in page.children()) walk(k, i + 1, false, shapes)
            slides.add(Slide(fill(source, "style:drawing-page-properties"), fillPicture(source, "style:drawing-page-properties"), shapes))
        }
        if (width < 50f || height < 50f) { width = 793.7f; height = 595.3f }
        return Deck(width, height, slides) { bytes(it) }
    }
}
