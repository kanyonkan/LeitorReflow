package com.leitor.reflow

/** Modelo de uma apresentação (medidas em pontos) e a diagramação de cada slide, sem depender do Android. */

class Style(val size: Float, val bold: Boolean, val italic: Boolean, val underline: Boolean, val color: Int)

class Run(val text: String, val style: Style)

class Para(
    val runs: List<Run>,
    val align: Int = 0, // 0 esquerda, 1 centro, 2 direita, 3 justificado (como esquerda)
    val marL: Float = 0f,
    val indent: Float = 0f,
    val bullet: String? = null,
    val spaceBefore: Float = 0f,
    val spaceAfter: Float = 0f,
    val lineSpacing: Float = 1f,
    val emptySize: Float = 18f // altura de um parágrafo vazio
)

class TextBody(
    val paras: List<Para>,
    val left: Float = 7.2f, val top: Float = 3.6f, val right: Float = 7.2f, val bottom: Float = 3.6f,
    val anchor: Int = 0, // 0 em cima, 1 no meio, 2 embaixo
    val scale: Float = 1f,
    val wrap: Boolean = true,
    val shrink: Boolean = true // reduzir a letra quando o texto não cabe
)

class Fill(val color: Int, val color2: Int = color, val angle: Float = 90f)

class Picture(val key: String, val cropL: Float = 0f, val cropT: Float = 0f, val cropR: Float = 0f, val cropB: Float = 0f)

class Shape(
    val x: Float, val y: Float, val w: Float, val h: Float,
    val geom: String = "rect", // rect, ellipse, roundRect, line, triangle, diamond, rightArrow, leftArrow
    val fill: Fill? = null,
    val line: Int? = null,
    val lineWidth: Float = 0.75f,
    val picture: Picture? = null,
    val text: TextBody? = null,
    val rotation: Float = 0f,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val dash: FloatArray? = null, // traço e intervalo, em pontos
    val startDot: Float = 0f, // diâmetro da bolinha na ponta da linha (0 = sem)
    val endDot: Float = 0f
)

class Slide(val background: Fill?, val backPicture: Picture?, val shapes: List<Shape>)

class Deck(val width: Float, val height: Float, val slides: List<Slide>, val image: (String) -> ByteArray?)

/** O que o desenho precisa saber fazer; no app é o Canvas do Android. Todas as medidas em pontos. */
interface Painter {
    fun measure(text: String, style: Style, scale: Float): Float
    fun text(text: String, x: Float, baseline: Float, style: Style, scale: Float)
    fun fill(geom: String, x: Float, y: Float, w: Float, h: Float, fill: Fill)
    fun stroke(geom: String, x: Float, y: Float, w: Float, h: Float, color: Int, width: Float, dash: FloatArray? = null)
    fun picture(bytes: ByteArray?, x: Float, y: Float, w: Float, h: Float, crop: Picture)
    fun save()
    fun rotate(degrees: Float, cx: Float, cy: Float)
    fun flip(h: Boolean, v: Boolean, cx: Float, cy: Float)
    fun restore()
}

object SlideLayout {

    fun draw(deck: Deck, slide: Slide, p: Painter) {
        p.fill("rect", 0f, 0f, deck.width, deck.height, slide.background ?: Fill(0xFFFFFFFF.toInt()))
        slide.backPicture?.let { p.picture(deck.image(it.key), 0f, 0f, deck.width, deck.height, it) }
        for (s in slide.shapes) shape(deck, s, p)
    }

    private fun shape(deck: Deck, s: Shape, p: Painter) {
        p.save()
        val cx = s.x + s.w / 2
        val cy = s.y + s.h / 2
        if (s.rotation != 0f) p.rotate(s.rotation, cx, cy)
        p.save()
        if (s.flipH || s.flipV) p.flip(s.flipH, s.flipV, cx, cy)
        // sem altura ou sem largura é um traço: o Android não desenha retângulo assim
        val thin = s.picture == null && (s.w < 1f || s.h < 1f)
        val geom = if (thin) "line" else s.geom
        s.fill?.let { p.fill(geom, s.x, s.y, s.w, s.h, it) }
        s.picture?.let { p.picture(deck.image(it.key), s.x, s.y, s.w, s.h, it) }
        s.line?.let { color ->
            p.stroke(geom, s.x, s.y, s.w, s.h, color, s.lineWidth, s.dash)
            fun dot(x: Float, y: Float, d: Float) {
                if (d > 0f) p.fill("ellipse", x - d / 2, y - d / 2, d, d, Fill(color))
            }
            dot(s.x, s.y, s.startDot)
            dot(s.x + s.w, s.y + s.h, s.endDot)
        }
        p.restore() // o texto não é espelhado
        s.text?.let { text(deck, s, it, p) }
        p.restore()
    }

    private class Piece(val text: String, val style: Style, val width: Float)
    private class Line(
        val pieces: List<Piece>, val para: Para, val first: Boolean, val height: Float, val size: Float,
        val before: Float, val after: Float
    )

    private val token = Regex("\n|[^ \n]+ *| +")

    private fun lines(body: TextBody, width: Float, p: Painter, scale: Float): List<Line> {
        val out = ArrayList<Line>()
        for (para in body.paras) {
            var pieces = ArrayList<Piece>()
            var used = 0f
            var first = true
            val start = out.size
            fun emit() {
                var size = 0f
                for (x in pieces) size = maxOf(size, x.style.size)
                if (size == 0f) size = para.emptySize
                out.add(Line(pieces, para, first, size * scale * 1.2f * para.lineSpacing, size * scale, 0f, 0f))
                pieces = ArrayList()
                used = 0f
                first = false
            }
            fun room(): Float {
                var x = para.marL + if (first) para.indent else 0f
                if (first && para.bullet != null) x = para.marL
                return if (body.wrap) width - x else 100000f
            }
            for (run in para.runs) for (m in token.findAll(run.text)) {
                var t = m.value
                if (t == "\n") { emit(); continue }
                var w = p.measure(t, run.style, scale)
                if (pieces.isNotEmpty() && used + p.measure(t.trimEnd(), run.style, scale) > room()) emit()
                // palavra maior que a linha: quebra por letras
                while (t.length > 1 && w > room() && pieces.isEmpty()) {
                    var n = t.length - 1
                    while (n > 1 && p.measure(t.substring(0, n), run.style, scale) > room()) n--
                    val head = t.substring(0, n)
                    pieces.add(Piece(head, run.style, p.measure(head, run.style, scale)))
                    emit()
                    t = t.substring(n)
                    w = p.measure(t, run.style, scale)
                }
                pieces.add(Piece(t, run.style, w))
                used += w
            }
            emit()
            val a = out[start]
            out[start] = Line(a.pieces, para, true, a.height, a.size, para.spaceBefore * scale, a.after)
            val z = out.last()
            out[out.size - 1] = Line(z.pieces, para, z.first, z.height, z.size, z.before, para.spaceAfter * scale)
        }
        return out
    }

    private fun text(deck: Deck, s: Shape, body: TextBody, p: Painter) {
        if (body.paras.all { q -> q.runs.all { it.text.isBlank() } }) return
        val width = maxOf(10f, s.w - body.left - body.right)
        val height = s.h - body.top - body.bottom
        var scale = body.scale
        var lines = lines(body, width, p, scale)
        fun total() = lines.sumOf { (it.before + it.height + it.after).toDouble() }.toFloat()
        // texto maior que a caixa (as fontes do celular diferem das do computador): reduz um pouco
        while (body.shrink && height > 10f && total() > height * 1.04f && scale > body.scale * 0.55f) {
            scale *= 0.93f
            lines = lines(body, width, p, scale)
        }
        fun start() = s.y + body.top + when (body.anchor) {
            1 -> (height - total()) / 2
            2 -> height - total()
            else -> 0f
        }
        // as fontes do celular podem ser mais largas que as do arquivo: o texto não deve sair do slide
        val straight = s.rotation == 0f
        while (straight && (start() < 0f || start() + total() > deck.height) && scale > body.scale * 0.6f) {
            scale *= 0.96f
            lines = lines(body, width, p, scale)
        }
        var y = start()
        if (straight) y = maxOf(0f, minOf(y, deck.height - total()))
        for (line in lines) {
            y += line.before
            val para = line.para
            val used = line.pieces.sumOf { it.width.toDouble() }.toFloat() -
                (line.pieces.lastOrNull()?.let { it.width - p.measure(it.text.trimEnd(), it.style, scale) } ?: 0f)
            val lead = para.marL + if (line.first && para.bullet == null) para.indent else 0f
            var x = s.x + body.left + when {
                para.align == 1 -> lead + (width - lead - used) / 2
                para.align == 2 -> width - used
                else -> lead
            }
            val base = y + line.size * 0.95f
            val firstStyle = line.pieces.firstOrNull()?.style
            if (line.first && para.bullet != null && firstStyle != null && line.pieces.any { it.text.isNotBlank() }) {
                val bs = Style(firstStyle.size, false, false, false, firstStyle.color)
                val w = p.measure(para.bullet + " ", bs, scale)
                val bx = if (para.align == 0 || para.align == 3) s.x + body.left + maxOf(0f, para.marL + para.indent) else x - w
                p.text(para.bullet, bx, base, bs, scale)
                if (para.align == 0 || para.align == 3) x = maxOf(x, bx + w)
            }
            // palavras do mesmo estilo são desenhadas juntas, para o espaçamento ficar uniforme
            var i = 0
            while (i < line.pieces.size) {
                val style = line.pieces[i].style
                val run = StringBuilder()
                while (i < line.pieces.size && line.pieces[i].style === style) run.append(line.pieces[i++].text)
                val t = run.toString()
                p.text(t, x, base, style, scale)
                x += p.measure(t, style, scale)
            }
            y += line.height + line.after
        }
    }
}
