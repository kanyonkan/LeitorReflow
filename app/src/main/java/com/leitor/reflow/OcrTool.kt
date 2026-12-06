package com.leitor.reflow

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File

/**
 * OCR da foto aberta: escolhe o idioma, marca a zona da foto (ou usa a foto inteira), lê o texto
 * (ML Kit, modelos dentro do aplicativo) e oferece copiar.
 */
object OcrTool {
    // o reconhecedor trabalha por alfabeto: o "latim" serve a português, inglês, espanhol, francês, alemão, italiano etc.
    private val langs = listOf(
        "latin" to "Latim (português, inglês, espanhol, francês, alemão, italiano…)",
        "zh" to "Chinês",
        "ja" to "Japonês",
        "ko" to "Coreano",
        "hi" to "Devanágari (hindi, marati, nepalês…)"
    )

    private fun recognizer(code: String): TextRecognizer = when (code) {
        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        "hi" -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun start(act: Activity, file: File, sz: IntArray) {
        val prefs = act.getSharedPreferences("leitor", Context.MODE_PRIVATE)
        var sel = langs.indexOfFirst { it.first == prefs.getString("ocrLang2", "latin") }.coerceAtLeast(0)
        AlertDialog.Builder(act)
            .setTitle("OCR: idioma do texto")
            .setSingleChoiceItems(langs.map { it.second }.toTypedArray(), sel) { _, w -> sel = w }
            .setPositiveButton("Continuar") { _, _ ->
                prefs.edit().putString("ocrLang2", langs[sel].first).apply()
                pickZone(act, file, sz, langs[sel].first)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun pickZone(act: Activity, file: File, sz: IntArray, lang: String) {
        Toast.makeText(act, "Preparando a foto…", Toast.LENGTH_SHORT).show()
        Thread {
            val prev = ImageFiles.decodeSized(file, 1600, sz)
            act.runOnUiThread {
                if (prev == null) {
                    Toast.makeText(act, "Não foi possível ler a foto.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                showZoneDialog(act, file, sz, lang, prev)
            }
        }.start()
    }

    private fun showZoneDialog(act: Activity, file: File, sz: IntArray, lang: String, prev: Bitmap) {
        val dlg = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.addView(TextView(act).apply {
            text = "Arraste o dedo sobre a foto para marcar a zona do texto (ou use a foto inteira)."
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(16, 16, 16, 16)
        })
        val sv = SelectView(act, prev)
        root.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(t: String, f: () -> Unit) = Button(act).apply {
            text = t
            isAllCaps = false
            setOnClickListener { f() }
            row.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        btn("Cancelar") { dlg.dismiss() }
        btn("Foto inteira") {
            dlg.dismiss()
            run(act, file, sz, lang, null)
        }
        btn("Extrair texto") {
            val fr = sv.fraction()
            if (fr == null) {
                Toast.makeText(act, "Marque a zona arrastando o dedo sobre a foto.", Toast.LENGTH_SHORT).show()
            } else {
                dlg.dismiss()
                run(act, file, sz, lang, fr)
            }
        }
        root.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dlg.setContentView(root)
        dlg.show()
    }

    /** [frac]: zona marcada em frações (0..1) da foto; null = foto inteira. */
    private fun run(act: Activity, file: File, sz: IntArray, lang: String, frac: RectF?) {
        val wait = AlertDialog.Builder(act)
            .setMessage("Lendo o texto…")
            .setCancelable(false)
            .show()
        Thread {
            var text = ""
            var err: String? = null
            try {
                val rect = if (frac == null) RectF(0f, 0f, sz[0].toFloat(), sz[1].toFloat())
                else RectF(frac.left * sz[0], frac.top * sz[1], frac.right * sz[0], frac.bottom * sz[1])
                val k = if (ImageFiles.isSvg(file)) 2f else 1f
                val outW = minOf(rect.width() * k, 4000f).toInt().coerceAtLeast(8)
                val outH = (outW * rect.height() / rect.width()).toInt().coerceAtLeast(8)
                var bmp = ImageFiles.decodeRegion(file, sz, rect, outW, outH)
                if (bmp == null) { // sem recorte direto (ex.: GIF): reduz a foto e corta
                    val full = ImageFiles.decodeSized(file, 3000, sz) ?: throw IllegalStateException("não foi possível ler a foto")
                    val l = (frac?.left ?: 0f) * full.width
                    val t = (frac?.top ?: 0f) * full.height
                    val r = (frac?.right ?: 1f) * full.width
                    val b = (frac?.bottom ?: 1f) * full.height
                    bmp = Bitmap.createBitmap(full, l.toInt().coerceIn(0, full.width - 1), t.toInt().coerceIn(0, full.height - 1),
                        (r - l).toInt().coerceIn(1, full.width), (b - t).toInt().coerceIn(1, full.height))
                }
                // pano branco: PNG/SVG com fundo transparente
                val flat = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(bmp, 0f, 0f, null) }
                val rec = recognizer(lang)
                try {
                    text = Tasks.await(rec.process(InputImage.fromBitmap(flat, 0))).text
                } finally {
                    rec.close()
                }
            } catch (e: Throwable) {
                err = e.message ?: e.toString()
            }
            act.runOnUiThread {
                try { wait.dismiss() } catch (_: Throwable) {}
                if (err != null) {
                    Toast.makeText(act, "OCR falhou: $err", Toast.LENGTH_LONG).show()
                } else {
                    showResult(act, text.trim())
                }
            }
        }.start()
    }

    private fun showResult(act: Activity, text: String) {
        if (text.isEmpty()) {
            AlertDialog.Builder(act).setTitle("OCR").setMessage("Nenhum texto foi encontrado. Tente marcar só a zona do texto, ou escolher outro idioma.")
                .setPositiveButton("Fechar", null).show()
            return
        }
        val input = EditText(act).apply {
            setText(text)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setHorizontallyScrolling(false)
            minLines = 6
            maxLines = 16
            gravity = Gravity.TOP or Gravity.START
            setTextIsSelectable(true)
        }
        val box = LinearLayout(act).apply {
            setPadding(40, 16, 40, 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(act)
            .setTitle("Texto reconhecido")
            .setView(box)
            .setPositiveButton("Copiar") { _, _ ->
                val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("OCR", input.text.toString()))
                Toast.makeText(act, "Texto copiado. Cole em outro aplicativo.", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    /** Foto ajustada à tela, com um retângulo que se marca arrastando o dedo. */
    private class SelectView(ctx: Context, val bmp: Bitmap) : View(ctx) {
        private val dst = RectF()
        private var sel: RectF? = null
        private var sx = 0f
        private var sy = 0f
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dim = Paint().apply { color = 0xAA000000.toInt() }
        private val stroke = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.parseColor("#FFC107")
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            val s = minOf(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
            val dw = bmp.width * s
            val dh = bmp.height * s
            dst.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
            sel = null
        }

        override fun onDraw(c: Canvas) {
            c.drawBitmap(bmp, null, dst, paint)
            val s = sel ?: return
            c.drawRect(dst.left, dst.top, dst.right, s.top, dim)
            c.drawRect(dst.left, s.bottom, dst.right, dst.bottom, dim)
            c.drawRect(dst.left, s.top, s.left, s.bottom, dim)
            c.drawRect(s.right, s.top, dst.right, s.bottom, dim)
            c.drawRect(s, stroke)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val x = e.x.coerceIn(dst.left, dst.right)
            val y = e.y.coerceIn(dst.top, dst.bottom)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = x
                    sy = y
                    sel = RectF(x, y, x, y)
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> sel = RectF(minOf(sx, x), minOf(sy, y), maxOf(sx, x), maxOf(sy, y))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val s = sel
                    if (s != null && (s.width() < 24f || s.height() < 24f)) sel = null
                }
            }
            invalidate()
            return true
        }

        fun fraction(): RectF? {
            val s = sel ?: return null
            return RectF(
                (s.left - dst.left) / dst.width(), (s.top - dst.top) / dst.height(),
                (s.right - dst.left) / dst.width(), (s.bottom - dst.top) / dst.height()
            )
        }
    }
}
