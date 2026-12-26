package com.leitor.reflow

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Apresentações .ppt, .pptx e .odp: cada slide é desenhado como uma figura, e o conjunto vira um zip
 * lido pelo visualizador de imagens (o mesmo dos quadrinhos, com zoom e troca de página).
 * Animações, transições, gráficos e figuras WMF/EMF não são reproduzidos.
 */
object SlidesBook {

    private const val TARGET = 1920 // largura (ou altura, se o slide for em pé) de cada figura

    fun toZip(src: File, dest: File, progress: ((Int) -> Unit)? = null) {
        require(src.length() <= 200L * 1024 * 1024) { "arquivo grande demais" }
        val head = src.inputStream().use { i -> ByteArray(2).also { i.read(it) } }
        // decide pelo conteúdo, não pela extensão (há arquivos com o nome trocado)
        if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
            ZipFile(src).use { zip ->
                val odp = zip.getEntry("ppt/presentation.xml") == null
                render(if (odp) OdpReader(zip).read() else PptxReader(zip).read(), dest, progress)
            }
        } else {
            render(PptReader(src.readBytes()).read(), dest, progress)
        }
    }

    private fun render(deck: Deck, dest: File, progress: ((Int) -> Unit)?) {
        require(deck.slides.isNotEmpty()) { "apresentação sem slides" }
        val k = TARGET / maxOf(deck.width, deck.height)
        val w = (deck.width * k).toInt().coerceIn(1, TARGET)
        val h = (deck.height * k).toInt().coerceIn(1, TARGET)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            ZipOutputStream(dest.outputStream().buffered()).use { zip ->
                deck.slides.forEachIndexed { i, slide ->
                    val canvas = Canvas(bitmap)
                    canvas.scale(k, k)
                    SlideLayout.draw(deck, slide, CanvasPainter(canvas, k))
                    zip.putNextEntry(ZipEntry("slide%04d.jpg".format(i + 1)))
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, zip)
                    zip.closeEntry()
                    progress?.invoke((i + 1) * 100 / deck.slides.size)
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Desenha em um Canvas já escalado para pontos ([k] = pixels por ponto). */
    private class CanvasPainter(private val canvas: Canvas, private val k: Float) : Painter {
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val faces = Array(4) { Typeface.create(Typeface.SANS_SERIF, it) }

        private fun prepare(style: Style, scale: Float) {
            textPaint.typeface = faces[(if (style.bold) Typeface.BOLD else 0) or (if (style.italic) Typeface.ITALIC else 0)]
            textPaint.textSize = style.size * scale
            textPaint.color = style.color
            textPaint.isUnderlineText = style.underline
        }

        override fun measure(text: String, style: Style, scale: Float): Float {
            prepare(style, scale)
            return textPaint.measureText(text)
        }

        override fun text(text: String, x: Float, baseline: Float, style: Style, scale: Float) {
            prepare(style, scale)
            canvas.drawText(text, x, baseline, textPaint)
        }

        private fun path(geom: String, x: Float, y: Float, w: Float, h: Float): Path {
            val p = Path()
            val r = RectF(x, y, x + w, y + h)
            fun poly(vararg v: Float) {
                p.moveTo(x + v[0] * w, y + v[1] * h)
                for (i in 2 until v.size step 2) p.lineTo(x + v[i] * w, y + v[i + 1] * h)
                p.close()
            }
            if (geom.startsWith("path ")) { // desenho livre, em frações da caixa
                val t = geom.split(' ')
                var i = 1
                fun px(k: Int) = x + t[k].toFloat() * w
                fun py(k: Int) = y + t[k].toFloat() * h
                while (i < t.size) when (t[i]) {
                    "M" -> { p.moveTo(px(i + 1), py(i + 2)); i += 3 }
                    "L" -> { p.lineTo(px(i + 1), py(i + 2)); i += 3 }
                    "C" -> { p.cubicTo(px(i + 1), py(i + 2), px(i + 3), py(i + 4), px(i + 5), py(i + 6)); i += 7 }
                    else -> { p.close(); i++ }
                }
                return p
            }
            when (geom) {
                "ellipse" -> p.addOval(r, Path.Direction.CW)
                "roundRect" -> p.addRoundRect(r, minOf(w, h) * 0.16f, minOf(w, h) * 0.16f, Path.Direction.CW)
                "triangle" -> poly(0.5f, 0f, 1f, 1f, 0f, 1f)
                "diamond" -> poly(0.5f, 0f, 1f, 0.5f, 0.5f, 1f, 0f, 0.5f)
                "rightArrow" -> poly(0f, 0.25f, 0.65f, 0.25f, 0.65f, 0f, 1f, 0.5f, 0.65f, 1f, 0.65f, 0.75f, 0f, 0.75f)
                "leftArrow" -> poly(1f, 0.25f, 0.35f, 0.25f, 0.35f, 0f, 0f, 0.5f, 0.35f, 1f, 0.35f, 0.75f, 1f, 0.75f)
                "line" -> { p.moveTo(x, y); p.lineTo(x + w, y + h) }
                else -> p.addRect(r, Path.Direction.CW)
            }
            return p
        }

        override fun fill(geom: String, x: Float, y: Float, w: Float, h: Float, fill: Fill) {
            if (geom == "line") return
            paint.style = Paint.Style.FILL
            paint.color = fill.color
            if (fill.color2 != fill.color) {
                val a = Math.toRadians(fill.angle.toDouble())
                val dx = (Math.cos(a) * w / 2).toFloat()
                val dy = (Math.sin(a) * h / 2).toFloat()
                val cx = x + w / 2
                val cy = y + h / 2
                paint.color = -0x1000000
                paint.shader = LinearGradient(cx - dx, cy - dy, cx + dx, cy + dy, fill.color, fill.color2, Shader.TileMode.CLAMP)
            }
            canvas.drawPath(path(geom, x, y, w, h), paint)
            paint.shader = null
        }

        override fun stroke(geom: String, x: Float, y: Float, w: Float, h: Float, color: Int, width: Float, dash: FloatArray?) {
            paint.style = Paint.Style.STROKE
            paint.color = color
            paint.strokeWidth = maxOf(width, 1f / k)
            paint.pathEffect = dash?.let { DashPathEffect(it, 0f) }
            canvas.drawPath(path(geom, x, y, w, h), paint)
            paint.pathEffect = null
        }

        override fun picture(bytes: ByteArray?, x: Float, y: Float, w: Float, h: Float, crop: Picture) {
            var bmp: Bitmap? = null
            if (bytes != null && w > 0 && h > 0) {
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                var sample = 1
                while (o.outWidth / (sample * 2) >= w * k || o.outHeight / (sample * 2) >= h * k) sample *= 2
                o.inJustDecodeBounds = false
                o.inSampleSize = sample
                bmp = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) } catch (_: Throwable) { null }
            }
            if (bmp == null) { // formato que o Android não lê: só um quadro
                stroke("rect", x, y, w, h, -0x666667, 1f)
                return
            }
            val l = (bmp.width * crop.cropL.coerceIn(0f, 0.95f)).toInt()
            val t = (bmp.height * crop.cropT.coerceIn(0f, 0.95f)).toInt()
            val r = maxOf(l + 1, (bmp.width * (1 - crop.cropR.coerceIn(0f, 0.95f))).toInt())
            val b = maxOf(t + 1, (bmp.height * (1 - crop.cropB.coerceIn(0f, 0.95f))).toInt())
            paint.style = Paint.Style.FILL
            paint.color = -0x1000000
            canvas.drawBitmap(bmp, Rect(l, t, r, b), RectF(x, y, x + w, y + h), paint)
            bmp.recycle()
        }

        override fun save() { canvas.save() }
        override fun rotate(degrees: Float, cx: Float, cy: Float) { canvas.rotate(degrees, cx, cy) }
        override fun flip(h: Boolean, v: Boolean, cx: Float, cy: Float) {
            canvas.scale(if (h) -1f else 1f, if (v) -1f else 1f, cx, cy)
        }
        override fun restore() { canvas.restore() }
    }
}
