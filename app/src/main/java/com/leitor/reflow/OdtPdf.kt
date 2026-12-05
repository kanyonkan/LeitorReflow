package com.leitor.reflow

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * Modo "Aproximado" do ODT: monta um PDF com o tamanho de página e as margens do documento, a partir do mesmo
 * conteúdo lido para o Refluxo (texto, negrito, itálico, sublinhado, tamanhos, alinhamento, listas, tabelas
 * simples, figuras, notas, comentários e alterações rastreadas). É uma aproximação: fontes do Android, quebras de
 * linha e de página diferentes das do original; colunas, cabeçalhos/rodapés, figuras flutuantes e links não são mantidos.
 */
object OdtPdf {
    private const val BASE_PT = 12f
    private const val PARA_GAP = 6f

    /** Gera o PDF em [out] e devolve o número de páginas. [progress] recebe 0..100. */
    fun build(odt: File, out: File, progress: (Int) -> Unit): Int {
        val ps = OdtBook.parse(odt)
        val pw = ps.pageW.toInt()
        val ph = ps.pageH.toInt()
        val ml = ps.mLeft
        val mt = ps.mTop
        val bodyW = (ps.pageW - ps.mLeft - ps.mRight).coerceAtLeast(60f)
        val bodyH = (ps.pageH - ps.mTop - ps.mBottom).coerceAtLeast(60f)
        val bottom = ps.pageH - ps.mBottom

        val doc = PdfDocument()
        var page: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var pageNo = 0
        var y = mt

        fun finishPage() {
            page?.let { doc.finishPage(it) }
            page = null
            canvas = null
        }
        fun newPage() {
            finishPage()
            pageNo++
            val p = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, pageNo).create())
            page = p
            canvas = p.canvas
            y = mt
        }

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.SERIF
            textSize = BASE_PT
            color = Color.BLACK
        }
        val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val zip = ZipFile(odt)
        try {
            val paras = ps.paras
            for ((i, p) in paras.withIndex()) {
                if (i % 15 == 0) progress(i * 100 / paras.size.coerceAtLeast(1))
                if (p.chapterStart && pageNo > 0 && y > mt + 1f) newPage()
                if (p.image != null) {
                    var bmp: Bitmap? = null
                    try {
                        val e = zip.getEntry(p.image)
                        if (e != null) {
                            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            zip.getInputStream(e).use { BitmapFactory.decodeStream(it, null, o) }
                            var sample = 1
                            while (o.outWidth / (sample * 2) >= bodyW * 2) sample *= 2
                            val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
                            bmp = zip.getInputStream(e).use { BitmapFactory.decodeStream(it, null, o2) }
                        }
                    } catch (_: Throwable) {
                    }
                    val b = bmp ?: continue
                    // tamanho natural (96 dpi) limitado ao corpo da página
                    val full = o2Width(zip, p.image, b)
                    var w = minOf(bodyW, full * 0.75f)
                    var h = w * b.height / b.width
                    if (h > bodyH) {
                        h = bodyH
                        w = h * b.width / b.height
                    }
                    if (page == null || y + h > bottom) {
                        if (page == null || y > mt + 1f) newPage()
                    }
                    val left = ml + (bodyW - w) / 2f
                    canvas!!.drawBitmap(b, null, RectF(left, y, left + w, y + h), imgPaint)
                    y += h + PARA_GAP
                    b.recycle()
                    continue
                }
                if (p.text.isEmpty()) continue

                val sp = SpannableStringBuilder(p.text)
                var align = Layout.Alignment.ALIGN_NORMAL
                var headingBefore = 0f
                for (f in p.fmts) {
                    val s = f.start.coerceIn(0, sp.length)
                    val e = f.end.coerceIn(0, sp.length)
                    if (e <= s) continue
                    val fl = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    when (f.kind) {
                        0 -> sp.setSpan(StyleSpan(Typeface.BOLD), s, e, fl)
                        1 -> sp.setSpan(StyleSpan(Typeface.ITALIC), s, e, fl)
                        2 -> sp.setSpan(UnderlineSpan(), s, e, fl)
                        3 -> {
                            sp.setSpan(RelativeSizeSpan(f.value.coerceIn(0.5f, 3f)), s, e, fl)
                            if (s == 0 && f.value >= 1.1f) headingBefore = 8f
                        }
                        4 -> align = Layout.Alignment.ALIGN_CENTER
                        5 -> align = Layout.Alignment.ALIGN_OPPOSITE
                        6 -> {
                            sp.setSpan(TypefaceSpan("monospace"), s, e, fl)
                            sp.setSpan(ForegroundColorSpan(0xFF9A62D8.toInt()), s, e, fl)
                            sp.setSpan(RelativeSizeSpan(0.92f), s, e, fl)
                        }
                        7 -> {
                            sp.setSpan(ForegroundColorSpan(0xFF2F86D6.toInt()), s, e, fl)
                            sp.setSpan(UnderlineSpan(), s, e, fl)
                        }
                        8 -> {
                            sp.setSpan(ForegroundColorSpan(0xFFD8483B.toInt()), s, e, fl)
                            sp.setSpan(StrikethroughSpan(), s, e, fl)
                        }
                    }
                }
                fun layoutOf(t: CharSequence): StaticLayout =
                    StaticLayout.Builder.obtain(t, 0, t.length, paint, bodyW.toInt())
                        .setAlignment(align).setLineSpacing(0f, 1.1f).setIncludePad(false).build()

                if (page == null) newPage() else if (y > mt + 1f) y += headingBefore
                val full = layoutOf(sp)
                val n = full.lineCount
                var line = 0
                while (line < n) {
                    if (page == null) newPage()
                    val avail = bottom - y
                    val top = full.getLineTop(line)
                    var end = line
                    while (end < n && full.getLineBottom(end) - top <= avail) end++
                    if (end == line) {
                        if (y > mt + 1f) {
                            newPage()
                            continue
                        }
                        end = line + 1 // linha maior que a página: desenha assim mesmo
                    }
                    val lay = if (line == 0 && end == n) full
                    else layoutOf(sp.subSequence(full.getLineStart(line), full.getLineEnd(end - 1)))
                    canvas!!.save()
                    canvas!!.translate(ml, y)
                    lay.draw(canvas!!)
                    canvas!!.restore()
                    y += lay.height.toFloat()
                    line = end
                    if (line < n) newPage()
                }
                y += PARA_GAP
            }
        } finally {
            try { zip.close() } catch (_: Throwable) {}
        }
        if (pageNo == 0) newPage()
        finishPage()
        progress(100)
        try {
            FileOutputStream(out).use { doc.writeTo(it) }
        } finally {
            doc.close()
        }
        return pageNo
    }

    /** Largura original da figura (a decodificada pode estar reduzida). */
    private fun o2Width(zip: ZipFile, name: String, decoded: Bitmap): Float {
        return try {
            val e = zip.getEntry(name) ?: return decoded.width.toFloat()
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            zip.getInputStream(e).use { BitmapFactory.decodeStream(it, null, o) }
            if (o.outWidth > 0) o.outWidth.toFloat() else decoded.width.toFloat()
        } catch (_: Throwable) {
            decoded.width.toFloat()
        }
    }
}
