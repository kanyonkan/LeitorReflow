package com.leitor.reflow

/** Lê um .ppt (PowerPoint 97-2003) para o modelo de slides. */
internal class PptReader(data: ByteArray) {

    private class Rec(val ver: Int, val inst: Int, val type: Int, val start: Int, val end: Int)

    private val d: ByteArray
    private val pictures: ByteArray?
    private val where = HashMap<Int, Int>()
    private var docId = -1

    init {
        val cfb = try { DocBook.Cfb(data) } catch (_: Exception) { throw IllegalArgumentException(BAD) }
        d = requireNotNull(cfb.stream("PowerPoint Document")) { BAD }
        pictures = cfb.stream("Pictures")
        val user = cfb.stream("Current User")
        require(user == null || user.size < 16 || i32(user, 12) != 0xF3D1C4DF.toInt()) { "apresentação protegida por senha" }
        // onde está a versão atual de cada objeto (o PowerPoint acrescenta as alterações no fim do arquivo)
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
    }

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
    private fun s16(b: ByteArray, o: Int) = u16(b, o).toShort().toInt()
    private fun i32(b: ByteArray, o: Int) = u16(b, o) or (u16(b, o + 2) shl 16)

    private fun recAt(b: ByteArray, p: Int, limit: Int): Rec? {
        if (p < 0 || p > limit - 8) return null
        val vi = u16(b, p)
        val len = i32(b, p + 4)
        if (len < 0 || len > limit - p - 8) return null
        return Rec(vi and 15, vi shr 4, u16(b, p + 2), p + 8, p + 8 + len)
    }

    private fun children(r: Rec): List<Rec> = records(r.start, r.end)
    private fun records(s: Int, e: Int): List<Rec> {
        val out = ArrayList<Rec>()
        var p = s
        while (true) {
            val r = recAt(d, p, e) ?: break
            out.add(r)
            p = r.end
        }
        return out
    }

    private fun find(r: Rec, type: Int, depth: Int = 0): Rec? {
        for (c in children(r)) {
            if (c.type == type) return c
            if (c.ver == 15 && depth < 12) find(c, type, depth + 1)?.let { return it }
        }
        return null
    }

    private fun persisted(id: Int): Rec? = where[id]?.let { recAt(d, it, d.size) }

    // ------------------------------------------------------------------ formatação do texto

    private class PFmt {
        var bullet: Boolean? = null
        var bulletChar: String? = null
        var align: Int? = null
        var lineSpacing: Int? = null
        var before: Int? = null
        var after: Int? = null
        var left: Int? = null
        var indent: Int? = null
    }

    private class CFmt {
        var bold: Boolean? = null
        var italic: Boolean? = null
        var underline: Boolean? = null
        var size: Int? = null
        var color: Int? = null // como no arquivo: R, G, B, índice
    }

    private class Cursor(var p: Int)

    private fun readPF(c: Cursor): PFmt {
        val f = PFmt()
        val m = i32(d, c.p); c.p += 4
        fun has(bit: Int) = m and (1 shl bit) != 0
        fun next(): Int { val v = s16(d, c.p); c.p += 2; return v }
        if (m and 0xF != 0) { val v = next(); if (has(0)) f.bullet = v and 1 != 0 }
        if (has(7)) f.bulletChar = next().toChar().toString()
        if (has(4)) next()
        if (has(6)) next()
        if (has(5)) c.p += 4
        if (has(11)) f.align = next()
        if (has(12)) f.lineSpacing = next()
        if (has(13)) f.before = next()
        if (has(14)) f.after = next()
        if (has(8)) f.left = next()
        if (has(10)) f.indent = next()
        if (has(15)) next()
        if (has(20)) { val n = next() and 0xFFFF; c.p += n * 4 }
        if (has(16)) next()
        if (m and 0xE0000 != 0) next()
        if (has(21)) next()
        return f
    }

    private fun readCF(c: Cursor): CFmt {
        val f = CFmt()
        val m = i32(d, c.p); c.p += 4
        fun has(bit: Int) = m and (1 shl bit) != 0
        fun next(): Int { val v = u16(d, c.p); c.p += 2; return v }
        if (m and 0xFFFF != 0) {
            val v = next()
            if (has(0)) f.bold = v and 1 != 0
            if (has(1)) f.italic = v and 2 != 0
            if (has(2)) f.underline = v and 4 != 0
        }
        if (has(16)) next()
        if (has(21)) next()
        if (has(22)) next()
        if (has(23)) next()
        if (has(17)) f.size = next()
        if (has(18)) { f.color = i32(d, c.p); c.p += 4 }
        if (has(19)) next()
        return f
    }

    /** Estilos do mestre por tipo de texto (título, corpo...) e nível. */
    private val masterStyles = HashMap<Int, Array<Pair<PFmt, CFmt>?>>()

    private fun readMasterStyle(r: Rec) {
        try {
            val c = Cursor(r.start)
            val levels = u16(d, c.p).coerceAtMost(5); c.p += 2
            val out = masterStyles.getOrPut(r.inst) { arrayOfNulls(5) }
            for (i in 0 until levels) {
                var level = i
                if (r.inst >= 5) { level = u16(d, c.p).coerceIn(0, 4); c.p += 2 }
                val pf = readPF(c)
                val cf = readCF(c)
                out[level] = pf to cf
            }
        } catch (_: Exception) {
        }
    }

    private class Text(var kind: Int, var text: String, var style: Rec? = null)

    private fun textOf(r: Rec): String =
        if (r.type == 0x0FA0) String(d, r.start, r.end - r.start, Charsets.UTF_16LE)
        else String(d, r.start, r.end - r.start, Charsets.ISO_8859_1)

    private fun rgb(v: Int, scheme: IntArray): Int {
        val flag = v ushr 24
        val c = if (flag == 0x08 || flag in 0..7 && flag != 0) scheme[(if (flag == 0x08) v and 255 else flag).coerceIn(0, 7)]
        else ((v and 255) shl 16) or (v and 0xFF00) or ((v shr 16) and 255)
        return 0xFF000000.toInt() or c
    }

    /** Cor dentro do texto: o byte alto diz se é RGB (0xFE) ou um índice do esquema. */
    private fun textColor(v: Int, scheme: IntArray): Int {
        val idx = v ushr 24
        val c = if (idx < 8) scheme[idx] else ((v and 255) shl 16) or (v and 0xFF00) or ((v shr 16) and 255)
        return 0xFF000000.toInt() or c
    }

    private fun paragraphs(t: Text, scheme: IntArray, number: Int): List<Para> {
        val text = t.text
        // trechos de formatação: (fim, formatação)
        val pfs = ArrayList<Triple<Int, Int, PFmt>>() // fim, nível, formatação
        val cfs = ArrayList<Pair<Int, CFmt>>()
        t.style?.let { r ->
            try {
                val c = Cursor(r.start)
                var done = 0
                while (done < text.length + 1 && c.p + 10 <= r.end) {
                    val n = i32(d, c.p); c.p += 4
                    val level = u16(d, c.p); c.p += 2
                    if (n <= 0) break
                    done += n
                    pfs.add(Triple(done, level, readPF(c)))
                }
                done = 0
                while (done < text.length + 1 && c.p + 8 <= r.end) {
                    val n = i32(d, c.p); c.p += 4
                    if (n <= 0) break
                    done += n
                    cfs.add(done to readCF(c))
                }
            } catch (_: Exception) {
            }
        }
        val kind = t.kind
        val base = when (kind) { 5, 7, 8 -> 1; 6 -> 0; else -> kind }
        val isTitle = base == 0
        val out = ArrayList<Para>()
        var pos = 0
        for (line in text.split('\r')) {
            val pfRun = pfs.firstOrNull { pos < it.first }
            val level = (pfRun?.second ?: 0).coerceIn(0, 4)
            val own = pfRun?.third
            val masters = listOfNotNull(masterStyles[kind]?.get(level), masterStyles[base]?.get(level),
                masterStyles[base]?.get(0), masterStyles[4]?.get(0))
            fun <T> p(get: (PFmt) -> T?): T? = own?.let(get) ?: masters.firstNotNullOfOrNull { get(it.first) }
            val runs = ArrayList<Run>()
            var i = 0
            var size = 0f
            while (i <= line.length) {
                val at = pos + i
                val run = cfs.firstOrNull { at < it.first }
                val end = minOf(line.length, (run?.first ?: Int.MAX_VALUE) - pos)
                fun <T> ch(get: (CFmt) -> T?): T? = run?.second?.let(get) ?: masters.firstNotNullOfOrNull { get(it.second) }
                val sz = (ch { it.size } ?: if (isTitle) 44 else if (base == 1) 28 else 18).toFloat()
                if (size == 0f) size = sz
                val color = ch { it.color }?.let { textColor(it, scheme) } ?: (0xFF000000.toInt() or scheme[if (isTitle) 3 else 1])
                if (end > i) {
                    var s = line.substring(i, end).replace('\u000B', '\n').replace('\t', ' ')
                    if (s == "*") s = number.toString()
                    runs.add(Run(s, Style(sz, ch { it.bold } ?: false, ch { it.italic } ?: false, ch { it.underline } ?: false, color)))
                }
                if (end >= line.length) break
                i = maxOf(end, i + 1)
            }
            fun gap(v: Int?): Float = if (v == null) 0f else if (v < 0) -v / 8f else v / 100f * size
            val bulleted = p { it.bullet } ?: (base == 1)
            val left = (p { it.left } ?: 0) / 8f
            val indent = (p { it.indent } ?: 0) / 8f
            out.add(
                Para(
                    runs, when (p { it.align } ?: if (kind == 5 || kind == 6) 1 else 0) { 1 -> 1; 2 -> 2; 3 -> 3; else -> 0 },
                    left, indent - left,
                    if (bulleted && line.isNotBlank()) safeBullet(p { it.bulletChar } ?: "•") else null,
                    gap(p { it.before }), gap(p { it.after }),
                    ((p { it.lineSpacing } ?: 100).takeIf { it > 0 } ?: 100) / 100f, size
                )
            )
            pos += line.length + 1
        }
        return out
    }

    // ------------------------------------------------------------------ desenho

    private class Page(
        val container: Rec, val master: Int, val flags: Int, val scheme: IntArray?, val outline: List<Text>
    )

    private fun page(container: Rec, outline: List<Text>): Page {
        var master = 0
        var flags = 7
        var scheme: IntArray? = null
        for (c in children(container)) {
            if (c.type == 0x03EF && c.end - c.start >= 22) {
                master = i32(d, c.start + 12)
                flags = u16(d, c.start + 20)
            } else if (c.type == 0x07F0 && c.inst == 1 && c.end - c.start >= 32) {
                scheme = IntArray(8) { k -> val v = i32(d, c.start + 4 * k); ((v and 255) shl 16) or (v and 0xFF00) or ((v shr 16) and 255) }
            }
        }
        return Page(container, master, flags, scheme, outline)
    }

    private val store = ArrayList<Rec>()

    private fun picture(n: Int, cropL: Float, cropT: Float, cropR: Float, cropB: Float): Picture? =
        if (n >= 1 && n <= store.size) Picture(n.toString(), cropL, cropT, cropR, cropB) else null

    private fun imageBytes(key: String): ByteArray? {
        val e = store.getOrNull((key.toIntOrNull() ?: return null) - 1) ?: return null
        val p = pictures ?: return null
        if (e.type != 0xF007 || e.end - e.start < 36) return null
        val b = recAt(p, i32(d, e.start + 28), p.size) ?: return null
        val two = when (b.type) {
            0xF01D, 0xF02A -> b.inst == 0x46B || b.inst == 0x6E3
            0xF01E -> b.inst == 0x6E1
            else -> return null // WMF, EMF etc.
        }
        val from = b.start + (if (two) 33 else 17)
        return if (from < b.end) p.copyOfRange(from, b.end) else null
    }

    private class Frame(val dx: Float, val dy: Float, val sx: Float, val sy: Float)

    private val geoms = mapOf(2 to "roundRect", 3 to "ellipse", 4 to "diamond", 5 to "triangle", 13 to "rightArrow",
        66 to "leftArrow", 20 to "line", 32 to "line")

    /**
     * [template]: true quando é o mestre (só entram os enfeites, não as caixas de marcador de posição).
     */
    private fun shape(
        sp: Rec, frame: Frame, scheme: IntArray, page: Page, template: Boolean, number: Int,
        inherit: Map<Int, FloatArray>, out: ArrayList<Shape>, used: HashSet<Int>
    ) {
        var type = 0
        var flags = 0
        val props = HashMap<Int, Int>()
        var box: FloatArray? = null
        var placeholder = -1
        var textbox: Rec? = null
        for (c in children(sp)) when (c.type) {
            0xF00A -> { type = c.inst; flags = i32(d, c.start + 4) }
            0xF00B, 0xF122 -> {
                var p = c.start
                repeat(c.inst) {
                    if (p + 6 <= c.end) props[u16(d, p) and 0x3FFF] = i32(d, p + 2)
                    p += 6
                }
            }
            0xF010 -> box = if (c.end - c.start == 8)
                floatArrayOf(s16(d, c.start + 2) / 8f, s16(d, c.start) / 8f, s16(d, c.start + 4) / 8f, s16(d, c.start + 6) / 8f)
            else floatArrayOf(i32(d, c.start + 4) / 8f, i32(d, c.start) / 8f, i32(d, c.start + 8) / 8f, i32(d, c.start + 12) / 8f)
            0xF00F -> box = floatArrayOf(
                frame.dx + frame.sx * i32(d, c.start), frame.dy + frame.sy * i32(d, c.start + 4),
                frame.dx + frame.sx * i32(d, c.start + 8), frame.dy + frame.sy * i32(d, c.start + 12)
            )
            0xF011 -> find(c, 0x0BC3)?.let { placeholder = d[it.start + 4].toInt() and 255 }
            0xF00D -> textbox = c
        }
        if (flags and 0x408 != 0 && flags and 0x400 != 0) return // fundo
        if (template && placeholder >= 0) return
        val b = box ?: (if (placeholder >= 0) inherit[placeholder] else null) ?: return

        fun flag(id: Int, bit: Int, default: Boolean): Boolean {
            val v = props[id] ?: return default
            return if (v and (1 shl (bit + 16)) != 0) v and (1 shl bit) != 0 else default
        }
        val drawn = type != 0 && type != 75 && type != 202 && placeholder < 0
        var fill: Fill? = null
        if (flag(0x1BF, 4, drawn)) {
            val c1 = props[0x181]?.let { rgb(it, scheme) } ?: (0xFF000000.toInt() or scheme[4])
            fill = if ((props[0x180] ?: 0) in 4..7) Fill(c1, props[0x183]?.let { rgb(it, scheme) } ?: -1) else Fill(c1)
        }
        val line = if (flag(0x1FF, 3, drawn)) props[0x1C0]?.let { rgb(it, scheme) } ?: (0xFF000000.toInt() or scheme[1]) else null
        fun fixed(id: Int) = (props[id] ?: 0) / 65536f
        val pic = props[0x104]?.let { picture(it, fixed(0x102), fixed(0x100), fixed(0x103), fixed(0x101)) }

        // texto da caixa (ou o da estrutura de tópicos que ela cita)
        var body: TextBody? = null
        val texts = ArrayList<Text>()
        textbox?.let { tb ->
            var kind = 4
            var current: Text? = null
            for (c in children(tb)) when (c.type) {
                0x0F9F -> kind = i32(d, c.start)
                0x0FA0, 0x0FA8 -> Text(kind, textOf(c)).also { current = it; texts.add(it) }
                0x0FA1 -> current?.style = c
                0x0F9E -> {
                    val i = i32(d, c.start)
                    page.outline.getOrNull(i)?.let { if (used.add(i)) texts.add(it) }
                }
            }
        }
        if (texts.isNotEmpty()) {
            val kind = texts[0].kind
            val anchor = when (props[0x87] ?: if (kind == 0 || kind == 6) 1 else 0) { 1, 4 -> 1; 2, 5 -> 2; else -> 0 }
            fun inset(id: Int, def: Float) = props[id]?.div(12700f) ?: def
            body = TextBody(
                texts.flatMap { paragraphs(it, scheme, number) },
                inset(0x81, 7.2f), inset(0x82, 3.6f), inset(0x83, 7.2f), inset(0x84, 3.6f),
                anchor, 1f, (props[0x85] ?: 0) != 2
            )
        }
        var x0 = minOf(b[0], b[2]); var y0 = minOf(b[1], b[3])
        var w = Math.abs(b[2] - b[0]); var h = Math.abs(b[3] - b[1])
        val rotation = ((props[0x4] ?: 0) / 65536f) % 360f
        // girada perto de 90°, o arquivo guarda a caixa já deitada
        val a = (rotation + 360f) % 180f
        if (a > 45f && a < 135f) {
            val cx = x0 + w / 2; val cy = y0 + h / 2
            val t = w; w = h; h = t
            x0 = cx - w / 2; y0 = cy - h / 2
        }
        out.add(
            Shape(x0, y0, w, h, geoms[type] ?: "rect", fill, line, (props[0x1CB] ?: 9525) / 12700f, pic, body,
                rotation, flags and 0x40 != 0, flags and 0x80 != 0)
        )
    }

    private fun group(
        g: Rec, frame: Frame, scheme: IntArray, page: Page, template: Boolean, number: Int,
        inherit: Map<Int, FloatArray>, out: ArrayList<Shape>, used: HashSet<Int>, depth: Int
    ) {
        val kids = children(g)
        var inner = frame
        kids.firstOrNull()?.takeIf { it.type == 0xF004 }?.let { head ->
            var coords: FloatArray? = null
            var box: FloatArray? = null
            for (c in children(head)) when (c.type) {
                0xF009 -> coords = FloatArray(4) { i32(d, c.start + 4 * it).toFloat() }
                0xF010 -> box = if (c.end - c.start == 8)
                    floatArrayOf(s16(d, c.start + 2) / 8f, s16(d, c.start) / 8f, s16(d, c.start + 4) / 8f, s16(d, c.start + 6) / 8f)
                else floatArrayOf(i32(d, c.start + 4) / 8f, i32(d, c.start) / 8f, i32(d, c.start + 8) / 8f, i32(d, c.start + 12) / 8f)
                0xF00F -> box = floatArrayOf(
                    frame.dx + frame.sx * i32(d, c.start), frame.dy + frame.sy * i32(d, c.start + 4),
                    frame.dx + frame.sx * i32(d, c.start + 8), frame.dy + frame.sy * i32(d, c.start + 12)
                )
            }
            val k = coords
            val b = box
            if (k != null && b != null && k[2] > k[0] && k[3] > k[1]) {
                val sx = (b[2] - b[0]) / (k[2] - k[0])
                val sy = (b[3] - b[1]) / (k[3] - k[1])
                inner = Frame(b[0] - k[0] * sx, b[1] - k[1] * sy, sx, sy)
            }
        }
        kids.forEachIndexed { i, c ->
            if (c.type == 0xF003 && depth < 12) group(c, inner, scheme, page, template, number, inherit, out, used, depth + 1)
            else if (c.type == 0xF004 && i > 0) shape(c, inner, scheme, page, template, number, inherit, out, used)
        }
    }

    private fun tables(page: Page, scheme: IntArray, template: Boolean, number: Int,
        inherit: Map<Int, FloatArray>, out: ArrayList<Shape>, used: HashSet<Int>) {
        val dg = find(page.container, 0xF002) ?: return
        for (c in children(dg)) if (c.type == 0xF003)
            group(c, Frame(0f, 0f, 0.125f, 0.125f), scheme, page, template, number, inherit, out, used, 0)
    }

    /** Fundo definido na forma especial do desenho. */
    private fun background(page: Page, scheme: IntArray): Pair<Fill?, Picture?> {
        val dg = find(page.container, 0xF002) ?: return null to null
        for (sp in children(dg)) if (sp.type == 0xF004) {
            val props = HashMap<Int, Int>()
            var back = false
            for (c in children(sp)) {
                if (c.type == 0xF00A) back = i32(d, c.start + 4) and 0x400 != 0
                if (c.type == 0xF00B) {
                    var p = c.start
                    repeat(c.inst) { if (p + 6 <= c.end) props[u16(d, p) and 0x3FFF] = i32(d, p + 2); p += 6 }
                }
            }
            if (!back) continue
            val type = props[0x180] ?: 0
            if (type == 2 || type == 3) return null to props[0x186]?.let { picture(it, 0f, 0f, 0f, 0f) }
            val c1 = props[0x181]?.let { rgb(it, scheme) } ?: (0xFF000000.toInt() or scheme[0])
            return (if (type in 4..7) Fill(c1, props[0x183]?.let { rgb(it, scheme) } ?: -1) else Fill(c1)) to null
        }
        return null to null
    }

    /** Posições das caixas do mestre, para os slides que não repetem a âncora. */
    private fun anchors(page: Page): Map<Int, FloatArray> {
        val width = slideWidth
        val height = slideHeight
        val title = floatArrayOf(width * 0.07f, height * 0.06f, width * 0.93f, height * 0.22f)
        val body = floatArrayOf(width * 0.07f, height * 0.27f, width * 0.93f, height * 0.92f)
        return mapOf(13 to title, 15 to floatArrayOf(width * 0.07f, height * 0.3f, width * 0.93f, height * 0.52f),
            14 to body, 16 to floatArrayOf(width * 0.15f, height * 0.56f, width * 0.85f, height * 0.82f))
    }

    private var slideWidth = 720f
    private var slideHeight = 540f

    fun read(): Deck {
        val top = records(0, d.size)
        val document = requireNotNull(persisted(docId)?.takeIf { it.type == 0x03E8 } ?: top.lastOrNull { it.type == 0x03E8 }) {
            "apresentação danificada"
        }
        find(document, 0x03E9)?.let {
            slideWidth = i32(d, it.start) / 8f
            slideHeight = i32(d, it.start + 4) / 8f
        }
        require(slideWidth in 50f..5000f && slideHeight in 50f..5000f) { "apresentação danificada" }
        find(document, 0xF001)?.let { store.addAll(children(it)) }
        // estilo padrão do documento (tipo "outro")
        find(document, 0x0FA3)?.let { readMasterStyle(it) }

        val slideIds = ArrayList<Int>()
        val outlines = ArrayList<ArrayList<Text>>()
        val masters = HashMap<Int, Page>() // slideId -> mestre
        for (list in children(document).filter { it.type == 0x0FF0 }) {
            var kind = 1
            for (r in children(list)) when (r.type) {
                0x03F3 -> {
                    if (list.inst == 0) { slideIds.add(i32(d, r.start)); outlines.add(ArrayList()) }
                    if (list.inst == 1) persisted(i32(d, r.start))?.let { masters[i32(d, r.start + 12)] = page(it, emptyList()) }
                }
                0x0F9F -> kind = i32(d, r.start)
                0x0FA0, 0x0FA8 -> if (list.inst == 0) outlines.lastOrNull()?.add(Text(kind, textOf(r)))
                0x0FA1 -> if (list.inst == 0) outlines.lastOrNull()?.lastOrNull()?.style = r
            }
        }
        for (m in masters.values) for (c in children(m.container)) if (c.type == 0x0FA3) readMasterStyle(c)

        var containers = slideIds.map { persisted(it)?.takeIf { r -> r.type == 0x03EE } }
        if (containers.all { it == null }) containers = top.filter { it.type == 0x03EE }
        require(containers.size <= 600) { "apresentação com slides demais" }
        val defaultScheme = intArrayOf(0xFFFFFF, 0, 0x808080, 0, 0xBBE0E3, 0x333399, 0x009999, 0x99CC00)
        val slides = ArrayList<Slide>()
        containers.forEachIndexed { n, container ->
            if (container == null) return@forEachIndexed
            val slide = page(container, outlines.getOrNull(n) ?: emptyList())
            // slide oculto
            if (children(container).any { it.type == 0x03F9 && it.end - it.start >= 11 && d[it.start + 10].toInt() and 4 != 0 }) return@forEachIndexed
            var master = masters[slide.master]
            val chain = ArrayList<Page>()
            while (master != null && chain.size < 3 && master !in chain) {
                chain.add(master)
                master = if (master.master != 0) masters[master.master] else null
            }
            val scheme = (if (slide.flags and 2 == 0) slide.scheme else chain.firstOrNull()?.scheme ?: slide.scheme) ?: defaultScheme
            val source = if (slide.flags and 4 != 0) chain.firstOrNull() ?: slide else slide
            val (fill, pic) = background(source, scheme)
            val shapes = ArrayList<Shape>()
            val inherit = anchors(slide)
            val used = HashSet<Int>()
            if (slide.flags and 1 != 0) chain.firstOrNull()?.let { tables(it, scheme, true, n + 1, inherit, shapes, HashSet()) }
            tables(slide, scheme, false, n + 1, inherit, shapes, used)
            slides.add(Slide(fill ?: Fill(0xFF000000.toInt() or scheme[0]), pic, shapes))
        }
        return Deck(slideWidth, slideHeight, slides) { imageBytes(it) }
    }

    private companion object {
        const val BAD = "este arquivo não é uma apresentação válida"
    }
}
