package com.leitor.reflow

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.util.zip.ZipFile

/** Lê um .pptx para o modelo de slides, com o que ele herda do tema, do slide mestre e do leiaute. */
internal class PptxReader(private val zip: ZipFile) {

    private class Part(val path: String, val root: Element, val rels: Map<String, Pair<String, String>>)

    private val cache = HashMap<String, Part?>()
    private var theme: Map<String, Int> = emptyMap()
    private var clrMap: Map<String, String> = emptyMap()

    private fun bytes(path: String): ByteArray? {
        val e = zip.getEntry(path) ?: return null
        return zip.getInputStream(e).use { EpubOut.readLimited(it, 24 * 1024 * 1024) }
    }

    private fun xml(path: String): Element? =
        bytes(path)?.let { Jsoup.parse(String(it, Charsets.UTF_8), "", Parser.xmlParser()) }

    private fun part(path: String?): Part? = if (path == null) null else cache.getOrPut(path) {
        val root = xml(path) ?: return@getOrPut null
        val dir = path.substringBeforeLast('/')
        val rels = HashMap<String, Pair<String, String>>()
        xml("$dir/_rels/${path.substringAfterLast('/')}.rels")?.getElementsByTag("Relationship")?.toList()?.forEach {
            if (it.attr("TargetMode") == "External") return@forEach
            val t = it.attr("Target")
            val out = ArrayList<String>()
            for (s in (if (t.startsWith("/")) t else "$dir/$t").split('/')) {
                if (s == "..") { if (out.isNotEmpty()) out.removeAt(out.size - 1) }
                else if (s.isNotEmpty() && s != ".") out.add(s)
            }
            rels[it.attr("Id")] = it.attr("Type").substringAfterLast('/') to out.joinToString("/")
        }
        Part(path, root, rels)
    }

    private fun Part.related(type: String) = rels.values.firstOrNull { it.first == type }?.second

    private fun Element.child(tag: String): Element? = children().firstOrNull { it.tagName() == tag }
    private fun Element.path(vararg tags: String): Element? {
        var e: Element? = this
        for (t in tags) e = e?.child(t)
        return e
    }
    private fun Element.first(tag: String): Element? = getElementsByTag(tag).first()
    private fun Element.num(name: String): Float? = attr(name).toFloatOrNull()
    private fun emu(e: Element, name: String) = (e.num(name) ?: 0f) / 12700f

    // ------------------------------------------------------------------ cores e preenchimentos

    private val colorTags = setOf("a:srgbClr", "a:schemeClr", "a:sysClr", "a:prstClr", "a:scrgbClr")

    private fun color(holder: Element?, placeholder: Int? = null): Int? {
        val c = holder?.children()?.firstOrNull { it.tagName() in colorTags } ?: return null
        var rgb: Int = when (c.tagName()) {
            "a:srgbClr" -> c.attr("val").toIntOrNull(16) ?: return null
            "a:sysClr" -> c.attr("lastClr").toIntOrNull(16) ?: 0
            "a:prstClr" -> mapOf("black" to 0, "white" to 0xFFFFFF, "red" to 0xFF0000, "green" to 0x008000,
                "blue" to 0x0000FF, "yellow" to 0xFFFF00, "gray" to 0x808080)[c.attr("val")] ?: 0x808080
            "a:scrgbClr" -> {
                fun v(n: String) = (((c.num(n) ?: 0f) / 100000f) * 255).toInt().coerceIn(0, 255)
                (v("r") shl 16) or (v("g") shl 8) or v("b")
            }
            else -> {
                val name = c.attr("val")
                if (name == "phClr") placeholder ?: theme["accent1"] ?: 0x4472C4
                else theme[clrMap[name] ?: name] ?: 0
            }
        } and 0xFFFFFF
        var r = (rgb shr 16) and 255
        var g = (rgb shr 8) and 255
        var b = rgb and 255
        var alpha = 255
        for (m in c.children()) {
            val v = (m.num("val") ?: continue) / 100000f
            when (m.tagName()) {
                "a:alpha" -> alpha = (255 * v).toInt().coerceIn(0, 255)
                "a:lumMod", "a:shade" -> { r = (r * v).toInt(); g = (g * v).toInt(); b = (b * v).toInt() }
                "a:lumOff" -> { r += (255 * v).toInt(); g += (255 * v).toInt(); b += (255 * v).toInt() }
                "a:tint" -> {
                    r = (255 - (255 - r) * v).toInt(); g = (255 - (255 - g) * v).toInt(); b = (255 - (255 - b) * v).toInt()
                }
            }
            r = r.coerceIn(0, 255); g = g.coerceIn(0, 255); b = b.coerceIn(0, 255)
        }
        rgb = (r shl 16) or (g shl 8) or b
        return (alpha shl 24) or rgb
    }

    private class FillResult(val fill: Fill?) // null dentro = "sem preenchimento"

    private fun fillOf(e: Element?, placeholder: Int? = null): FillResult? {
        for (c in e?.children() ?: return null) when (c.tagName()) {
            "a:noFill" -> return FillResult(null)
            "a:solidFill" -> return FillResult(color(c, placeholder)?.let { Fill(it) })
            "a:gradFill" -> {
                val stops = c.getElementsByTag("a:gs").toList().sortedBy { it.num("pos") ?: 0f }
                    .mapNotNull { color(it, placeholder) }
                if (stops.isEmpty()) return null
                val angle = (c.child("a:lin")?.num("ang") ?: 5400000f) / 60000f
                return FillResult(Fill(stops.first(), stops.last(), angle))
            }
            "a:pattFill" -> return FillResult(color(c.child("a:bgClr"), placeholder)?.let { Fill(it) })
        }
        return null
    }

    private fun picture(blipFill: Element?, owner: Part): Picture? {
        val id = blipFill?.child("a:blip")?.attr("r:embed") ?: return null
        val target = owner.rels[id]?.second ?: return null
        val src = blipFill.child("a:srcRect")
        fun c(n: String) = (src?.num(n) ?: 0f) / 100000f
        return Picture(target, c("l"), c("t"), c("r"), c("b"))
    }

    // ------------------------------------------------------------------ marcadores de posição

    private fun ph(shape: Element): Element? = shape.children().firstOrNull { it.tagName().startsWith("p:nv") }
        ?.path("p:nvPr", "p:ph")

    private fun kind(type: String) = when (type) {
        "title", "ctrTitle" -> "title"
        "", "body", "obj", "subTitle" -> "body"
        else -> type
    }

    private fun match(part: Part?, ph: Element, byIndex: Boolean): Element? {
        val tree = part?.root?.first("p:spTree") ?: return null
        val all = tree.getElementsByTag("p:sp").toList().mapNotNull { s -> ph(s)?.let { s to it } }
        val idx = ph.attr("idx")
        if (byIndex && idx.isNotEmpty()) all.firstOrNull { it.second.attr("idx") == idx }?.let { return it.first }
        return all.firstOrNull { kind(it.second.attr("type")) == kind(ph.attr("type")) }?.first
    }

    // ------------------------------------------------------------------ texto

    private fun find(chain: List<Element>, attr: String): String? =
        chain.firstOrNull { it.hasAttr(attr) }?.attr(attr)

    private fun textBody(
        tx: Element, styles: List<Element?>, bodies: List<Element>, defColor: Int, slideNumber: Int,
        shapeColor: Int? = null // cor de texto do estilo da forma: vale mais que os padrões gerais
    ): TextBody {
        val bodyPr = listOfNotNull(tx.child("a:bodyPr")) + bodies
        fun inset(n: String, d: Float) = find(bodyPr, n)?.toFloatOrNull()?.div(12700f) ?: d
        val fit = bodyPr.firstNotNullOfOrNull { it.child("a:normAutofit") }
        val scale = (fit?.num("fontScale") ?: 100000f) / 100000f
        val reduce = (fit?.num("lnSpcReduction") ?: 0f) / 100000f
        val counters = IntArray(10)
        val paras = tx.children().toList().filter { it.tagName() == "a:p" }.map { p ->
            val pPr = p.child("a:pPr")
            val level = pPr?.attr("lvl")?.toIntOrNull()?.coerceIn(0, 8) ?: 0
            val chain = listOfNotNull(pPr) + (listOfNotNull(tx.child("a:lstStyle")) + styles.filterNotNull())
                .mapNotNull { it.child("a:lvl${level + 1}pPr") ?: it.child("a:defPPr") }
            val defs = chain.mapNotNull { it.child("a:defRPr") }

            val own = listOfNotNull(pPr?.child("a:defRPr"), tx.child("a:lstStyle")?.child("a:lvl${level + 1}pPr")?.child("a:defRPr"))
            fun solid(e: Element) = color(e.child("a:solidFill")) ?: color(e.path("a:gradFill", "a:gsLst", "a:gs"))
            fun style(rPr: Element?): Style {
                val r = listOfNotNull(rPr) + defs
                val size = (find(r, "sz")?.toFloatOrNull() ?: 1800f) / 100f
                val link = rPr?.child("a:hlinkClick") != null
                val c = if (link) 0xFF000000.toInt() or (theme["hlink"] ?: 0x0563C1)
                else (listOfNotNull(rPr) + own).firstNotNullOfOrNull { solid(it) }
                    ?: shapeColor ?: defs.firstNotNullOfOrNull { solid(it) } ?: defColor
                return Style(size, find(r, "b") == "1", find(r, "i") == "1", link || (find(r, "u") ?: "none") != "none", c)
            }

            val runs = ArrayList<Run>()
            for (c in p.children()) when (c.tagName()) {
                "a:r", "a:fld" -> {
                    var t = c.child("a:t")?.wholeText() ?: ""
                    if (c.attr("type") == "slidenum") t = slideNumber.toString()
                    if (c.child("a:rPr")?.attr("cap") == "all") t = t.uppercase()
                    runs.add(Run(t.replace('\t', ' '), style(c.child("a:rPr"))))
                }
                "a:br" -> runs.add(Run("\n", style(c.child("a:rPr"))))
            }
            fun spacing(tag: String, size: Float): Float {
                val e = chain.firstNotNullOfOrNull { it.child(tag) } ?: return 0f
                e.child("a:spcPts")?.let { return (it.num("val") ?: 0f) / 100f }
                return (e.child("a:spcPct")?.num("val") ?: 0f) / 100000f * size
            }
            val size = runs.firstOrNull()?.style?.size ?: style(p.child("a:endParaRPr")).size
            var bullet: String? = null
            val bu = chain.firstNotNullOfOrNull { e ->
                e.children().firstOrNull { it.tagName() == "a:buNone" || it.tagName() == "a:buChar" || it.tagName() == "a:buAutoNum" }
            }
            if (runs.any { it.text.isNotBlank() }) {
                if (bu?.tagName() == "a:buAutoNum") {
                    val n = ++counters[level] + ((bu.attr("startAt").toIntOrNull() ?: 1) - 1)
                    val type = bu.attr("type")
                    val v = if (type.startsWith("alpha")) ('a' + (n - 1) % 26).toString() else n.toString()
                    bullet = (if (type.startsWith("alphaUc")) v.uppercase() else v) + if (type.endsWith("ParenR")) ")" else "."
                } else {
                    counters.fill(0, level)
                    if (bu?.tagName() == "a:buChar") bullet = safeBullet(bu.attr("char"))
                }
            }
            val line = chain.firstNotNullOfOrNull { it.child("a:lnSpc") }?.child("a:spcPct")?.num("val")?.div(100000f) ?: 1f
            Para(
                runs,
                when (find(chain, "algn")) { "ctr" -> 1; "r" -> 2; "just" -> 3; else -> 0 },
                (find(chain, "marL")?.toFloatOrNull() ?: 0f) / 12700f,
                (find(chain, "indent")?.toFloatOrNull() ?: 0f) / 12700f,
                bullet, spacing("a:spcBef", size), spacing("a:spcAft", size),
                (line - reduce).coerceIn(0.6f, 3f), size
            )
        }
        return TextBody(
            paras, inset("lIns", 7.2f), inset("tIns", 3.6f), inset("rIns", 7.2f), inset("bIns", 3.6f),
            when (find(bodyPr, "anchor")) { "ctr" -> 1; "b" -> 2; else -> 0 }, scale, find(bodyPr, "wrap") != "none",
            bodyPr.none { it.child("a:spAutoFit") != null } // caixa que cresce com o texto não reduz a letra
        )
    }

    // ------------------------------------------------------------------ formas

    /** Posição de um grupo: converte as coordenadas internas para as do slide. */
    private class Frame(val dx: Float, val dy: Float, val sx: Float, val sy: Float)

    private class Context(
        val owner: Part, val layout: Part?, val master: Part?, val number: Int, val templateOnly: Boolean
    )

    private fun walk(e: Element, f: Frame, c: Context, out: ArrayList<Shape>) {
        when (e.tagName()) {
            "p:sp", "p:cxnSp", "p:pic" -> shape(e, f, c, out)
            "p:grpSp" -> {
                val x = e.path("p:grpSpPr", "a:xfrm")
                val off = x?.child("a:off")
                val ext = x?.child("a:ext")
                val chOff = x?.child("a:chOff")
                val chExt = x?.child("a:chExt")
                var g = f
                if (off != null && ext != null && chOff != null && chExt != null) {
                    val kx = if (emu(chExt, "cx") > 0) emu(ext, "cx") / emu(chExt, "cx") else 1f
                    val ky = if (emu(chExt, "cy") > 0) emu(ext, "cy") / emu(chExt, "cy") else 1f
                    g = Frame(
                        f.dx + f.sx * (emu(off, "x") - emu(chOff, "x") * kx),
                        f.dy + f.sy * (emu(off, "y") - emu(chOff, "y") * ky), f.sx * kx, f.sy * ky
                    )
                }
                for (k in e.children()) walk(k, g, c, out)
            }
            "p:graphicFrame" -> if (!c.templateOnly) graphic(e, f, c, out)
            "mc:AlternateContent" -> (e.child("mc:Fallback") ?: e.child("mc:Choice"))?.children()?.forEach { walk(it, f, c, out) }
        }
    }

    private fun shape(e: Element, f: Frame, c: Context, out: ArrayList<Shape>) {
        val ph = ph(e)
        if (c.templateOnly && ph != null) return
        val fromLayout = ph?.let { match(c.layout, it, true) }
        // o mestre é procurado pelo tipo que o leiaute declara
        val fromMaster = ph?.let { match(c.master, fromLayout?.let { l -> ph(l) } ?: it, false) }
        val chain = listOfNotNull(e, fromLayout, fromMaster)
        val spPr = chain.mapNotNull { it.child("p:spPr") }
        val xfrm = spPr.firstNotNullOfOrNull { it.child("a:xfrm") } ?: return
        val off = xfrm.child("a:off") ?: return
        val ext = xfrm.child("a:ext") ?: return
        val style = e.child("p:style")
        val geom = spPr.firstNotNullOfOrNull { it.child("a:prstGeom") }?.attr("prst") ?: "rect"

        var fill: Fill? = null
        val declared = spPr.firstNotNullOfOrNull { fillOf(it) }
        if (declared != null) fill = declared.fill
        else style?.child("a:fillRef")?.let { r -> if (r.attr("idx") != "0") fill = color(r)?.let { Fill(it) } }

        var line: Int? = null
        var width = 0.75f
        val ln = spPr.firstNotNullOfOrNull { it.child("a:ln") }
        ln?.num("w")?.let { width = it / 12700f }
        val lineFill = fillOf(ln)
        if (lineFill != null) line = lineFill.fill?.color
        else style?.child("a:lnRef")?.let { r -> if (r.attr("idx") != "0") line = color(r) }

        val pic = if (e.tagName() == "p:pic") picture(e.child("p:blipFill"), c.owner)
        else picture(e.path("p:spPr", "a:blipFill"), c.owner)

        var body: TextBody? = null
        val tx = e.child("p:txBody")
        if (tx != null) {
            val type = fromLayout?.let { ph(it)?.attr("type") }?.ifEmpty { null } ?: ph?.attr("type") ?: ""
            val masterStyles = c.master?.root?.first("p:txStyles")
            val general = when {
                ph == null -> masterStyles?.child("p:otherStyle")
                kind(type) == "title" -> masterStyles?.child("p:titleStyle")
                kind(type) == "body" -> masterStyles?.child("p:bodyStyle")
                else -> masterStyles?.child("p:otherStyle")
            }
            val styles = ArrayList<Element?>()
            styles.add(fromLayout?.path("p:txBody", "a:lstStyle"))
            styles.add(fromMaster?.path("p:txBody", "a:lstStyle"))
            if (ph == null) styles.add(defaultStyle)
            styles.add(general)
            val def = 0xFF000000.toInt() or (theme[clrMap["tx1"] ?: "dk1"] ?: 0)
            body = textBody(tx, styles, chain.drop(1).mapNotNull { it.path("p:txBody", "a:bodyPr") }, def, c.number, color(style?.child("a:fontRef")))
        }
        out.add(
            Shape(
                f.dx + f.sx * emu(off, "x"), f.dy + f.sy * emu(off, "y"), f.sx * emu(ext, "cx"), f.sy * emu(ext, "cy"),
                if (e.tagName() == "p:cxnSp" || geom.contains("Connector")) "line" else geom,
                fill, line, width, pic, body, (xfrm.num("rot") ?: 0f) / 60000f,
                xfrm.attr("flipH") == "1", xfrm.attr("flipV") == "1"
            )
        )
    }

    private fun graphic(e: Element, f: Frame, c: Context, out: ArrayList<Shape>) {
        val x = e.child("p:xfrm") ?: return
        val off = x.child("a:off") ?: return
        val ext = x.child("a:ext") ?: return
        val left = f.dx + f.sx * emu(off, "x")
        val top = f.dy + f.sy * emu(off, "y")
        val w = f.sx * emu(ext, "cx")
        val h = f.sy * emu(ext, "cy")
        val table = e.first("a:tbl")
        if (table != null) {
            table(table, left, top, f, c, out)
            return
        }
        // SmartArt traz um desenho pronto em uma parte separada
        val dm = e.first("dgm:relIds")?.attr("r:dm")
        if (dm != null) {
            val drawings = c.owner.rels.values.filter { it.first == "diagramDrawing" }.map { it.second }
            val number = c.owner.rels[dm]?.second?.substringAfterLast("data")
            val target = drawings.firstOrNull { it.substringAfterLast("drawing") == number } ?: drawings.firstOrNull()
            val tree = part(target)?.root?.first("dsp:spTree")
            if (tree != null) {
                for (s in tree.getElementsByTag("dsp:sp").toList()) {
                    val copy = s.clone()
                    for (d in copy.allElements) if (d.tagName().startsWith("dsp:")) d.tagName("p:" + d.tagName().substring(4))
                    shape(copy, Frame(left, top, f.sx, f.sy), c, out)
                }
                return
            }
        }
        val label = if (e.first("c:chart") != null) "Gráfico" else "Objeto"
        out.add(placeholderBox(left, top, w, h, label))
    }

    private fun table(t: Element, left: Float, top: Float, f: Frame, c: Context, out: ArrayList<Shape>) {
        val cols = t.child("a:tblGrid")?.children()?.map { f.sx * emu(it, "w") } ?: return
        val pr = t.child("a:tblPr")
        val styled = pr?.child("a:tableStyleId") != null
        val accent = 0xFF000000.toInt() or (theme["accent1"] ?: 0x4472C4)
        fun light(v: Float): Int {
            fun m(x: Int) = (255 - (255 - x) * v).toInt()
            return 0xFF000000.toInt() or (m((accent shr 16) and 255) shl 16) or (m((accent shr 8) and 255) shl 8) or m(accent and 255)
        }
        var y = top
        t.children().toList().filter { it.tagName() == "a:tr" }.forEachIndexed { row, tr ->
            val h = f.sy * emu(tr, "h")
            var x = left
            var col = 0
            for (tc in tr.children().toList().filter { it.tagName() == "a:tc" }) {
                if (col >= cols.size) break
                val span = (tc.attr("gridSpan").toIntOrNull() ?: 1).coerceAtLeast(1)
                var w = 0f
                for (k in col until minOf(col + span, cols.size)) w += cols[k]
                if (tc.attr("hMerge") != "1" && tc.attr("vMerge") != "1") {
                    val tcPr = tc.child("a:tcPr")
                    val header = styled && row == 0 && pr?.attr("firstRow") == "1"
                    var fill = fillOf(tcPr)?.fill
                    if (fill == null && styled && fillOf(tcPr) == null)
                        fill = Fill(if (header) accent else light(if (row % 2 == 1) 0.4f else 0.2f))
                    var color = 0xFF000000.toInt() or (theme[clrMap["tx1"] ?: "dk1"] ?: 0)
                    if (header) color = 0xFFFFFFFF.toInt()
                    val body = tc.child("a:txBody")?.let { textBody(it, listOf(defaultStyle), emptyList(), color, c.number, if (header) color else null) }
                    val rows = (tc.attr("rowSpan").toIntOrNull() ?: 1).coerceAtLeast(1)
                    out.add(
                        Shape(x, y, w, h * rows, fill = fill,
                            line = if (styled) 0xFFFFFFFF.toInt() else 0xFF808080.toInt(), lineWidth = 1f, text = body)
                    )
                }
                if (tc.attr("hMerge") != "1") { x += w; col += span }
            }
            y += h
        }
    }

    private var defaultStyle: Element? = null

    fun read(): Deck {
        val pres = requireNotNull(part("ppt/presentation.xml")) { "este arquivo não é uma apresentação válida" }
        val size = pres.root.first("p:sldSz")
        val width = size?.let { emu(it, "cx") }?.takeIf { it > 50 } ?: 960f
        val height = size?.let { emu(it, "cy") }?.takeIf { it > 50 } ?: 540f
        defaultStyle = pres.root.first("p:defaultTextStyle")
        val slides = ArrayList<Slide>()
        var number = 0
        for (id in pres.root.getElementsByTag("p:sldId").toList()) {
            val slide = part(pres.rels[id.attr("r:id")]?.second) ?: continue
            number++
            require(number <= 600) { "apresentação com slides demais" }
            if (slide.root.first("p:sld")?.attr("show") == "0") continue // slide oculto
            val layout = part(slide.related("slideLayout"))
            val master = part(layout?.related("slideMaster"))
            theme = part(master?.related("theme"))?.root?.first("a:clrScheme")?.children()?.associate {
                val v = it.children().firstOrNull()
                it.tagName().substringAfter(':') to ((v?.attr(if (v.tagName() == "a:sysClr") "lastClr" else "val"))?.toIntOrNull(16) ?: 0)
            } ?: emptyMap()
            val map = HashMap<String, String>()
            master?.root?.first("p:clrMap")?.attributes()?.forEach { map[it.key] = it.value }
            slide.root.first("a:overrideClrMapping")?.attributes()?.forEach { map[it.key] = it.value }
            clrMap = map

            var background: Fill? = null
            var backPicture: Picture? = null
            for (p in listOfNotNull(slide, layout, master)) {
                val bg = p.root.first("p:cSld")?.child("p:bg") ?: continue
                val bgPr = bg.child("p:bgPr")
                if (bgPr != null) {
                    backPicture = picture(bgPr.child("a:blipFill"), p)
                    background = fillOf(bgPr)?.fill
                } else background = color(bg.child("p:bgRef"))?.let { Fill(it) }
                break
            }
            if (background == null) background = Fill(0xFF000000.toInt() or (theme[clrMap["bg1"] ?: "lt1"] ?: 0xFFFFFF))

            val shapes = ArrayList<Shape>()
            fun tree(p: Part?, templateOnly: Boolean) {
                val t = p?.root?.first("p:spTree") ?: return
                val ctx = Context(p, layout, master, number, templateOnly)
                for (k in t.children()) walk(k, Frame(0f, 0f, 1f, 1f), ctx, shapes)
            }
            val own = slide.root.first("p:sld")?.attr("showMasterSp") != "0"
            if (own && layout?.root?.first("p:sldLayout")?.attr("showMasterSp") != "0") tree(master, true)
            if (own) tree(layout, true)
            tree(slide, false)
            slides.add(Slide(background, backPicture, shapes))
        }
        return Deck(width, height, slides) { bytes(it) }
    }
}

/** Marcadores de fontes de símbolos viram um ponto, que toda fonte tem. */
internal fun safeBullet(s: String): String = if (s.isNotEmpty() && s[0] in "•◦▪–—*-‣○■□●►➢✓") s.substring(0, 1) else "•"

internal fun placeholderBox(x: Float, y: Float, w: Float, h: Float, label: String) = Shape(
    x, y, w, h, fill = Fill(0xFFEEEEEE.toInt()), line = 0xFF999999.toInt(),
    text = TextBody(listOf(Para(listOf(Run("$label (não exibido)", Style(14f, false, true, false, 0xFF555555.toInt()))), align = 1)), anchor = 1)
)
