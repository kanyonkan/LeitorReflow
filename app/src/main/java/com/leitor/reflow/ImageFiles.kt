package com.leitor.reflow

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.caverock.androidsvg.SVG
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Fotos soltas (JPG/JPEG, PNG, GIF, WebP, AVIF, SVG, HEIC/HEIF/HIF e ICO): lista as fotos da pasta, mede, decodifica já reduzida
 * e recorta partes em resolução total (zoom alto). A orientação gravada na foto (EXIF) é respeitada.
 */
object ImageFiles {
    val exts = listOf("jpg", "jpeg", "png", "gif", "webp", "avif", "svg", "heic", "heif", "hif", "ico")

    fun isImageName(n: String): Boolean {
        val l = n.lowercase()
        if (l.startsWith(".")) return false
        return exts.any { l.endsWith(".$it") }
    }

    @Volatile var lastError = ""
    lateinit var appCtx: Context
    private val uriMap = java.util.concurrent.ConcurrentHashMap<String, Uri>()
    private val resolved = java.util.concurrent.ConcurrentHashMap<String, File>()

    @Suppress("DEPRECATION")
    private fun queryUri(f: File): Uri? = try {
        val base = MediaStore.Files.getContentUri("external")
        appCtx.contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID), MediaStore.MediaColumns.DATA + "=?", arrayOf(f.path), null)?.use {
            if (it.moveToFirst()) ContentUris.withAppendedId(base, it.getLong(0)) else null
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Cartão de memória e pastas protegidas: o Android lista o arquivo mas não deixa abri-lo pelo caminho.
     * Nesse caso lê pelo índice de mídia e guarda uma cópia temporária, que é a que se decodifica.
     */
    fun resolve(f: File): File {
        if (f.canRead()) return f
        resolved[f.path]?.let { if (it.exists() && it.length() > 0) return it }
        try {
            val uri = uriMap[f.path] ?: queryUri(f) ?: return f
            val dir = File(appCtx.cacheDir, "imgcache")
            dir.mkdirs()
            val all = dir.listFiles()
            if (all != null && all.size > 40) all.sortedBy { it.lastModified() }.take(20).forEach { it.delete() }
            val out = File(dir, "${Math.abs(f.path.hashCode())}_${f.length()}.${f.extension.lowercase()}")
            if (!out.exists() || out.length() == 0L) {
                appCtx.contentResolver.openInputStream(uri)?.use { i -> FileOutputStream(out).use { o -> i.copyTo(o) } }
                    ?: return f
            }
            resolved[f.path] = out
            return out
        } catch (e: Throwable) {
            lastError = "cópia de ${f.path}: $e"
            return f
        }
    }

    /** Endereço do arquivo no índice de mídia (imagens primeiro, depois todos os arquivos), ou null. */
    @Suppress("DEPRECATION")
    fun mediaUri(f: File): Uri? {
        try {
            val img = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            appCtx.contentResolver.query(img, arrayOf(MediaStore.MediaColumns._ID), MediaStore.MediaColumns.DATA + "=?", arrayOf(f.path), null)?.use {
                if (it.moveToFirst()) return ContentUris.withAppendedId(img, it.getLong(0))
            }
        } catch (_: Throwable) {}
        return queryUri(f)
    }

    fun isSvg(f: File) = f.name.lowercase().endsWith(".svg")

    /** Caminho real do arquivo no armazenamento (para listar as outras fotos da pasta), ou null. */
    fun realFile(ctx: Context, uri: Uri): File? {
        try {
            if (uri.scheme == "file") return uri.path?.let { File(it) }
            if (uri.scheme != "content") return null
            if (DocumentsContract.isDocumentUri(ctx, uri)) {
                val id = DocumentsContract.getDocumentId(uri)
                when (uri.authority) {
                    "com.android.externalstorage.documents" -> {
                        val i = id.indexOf(':')
                        if (i > 0) {
                            val vol = id.substring(0, i)
                            val rel = id.substring(i + 1)
                            val base = if (vol.equals("primary", true)) "/storage/emulated/0" else "/storage/$vol"
                            return File(base, rel)
                        }
                    }
                    "com.android.providers.downloads.documents" -> {
                        if (id.startsWith("raw:")) return File(id.substring(4))
                    }
                    "com.android.providers.media.documents" -> {
                        val i = id.indexOf(':')
                        val n = id.substring(i + 1).toLongOrNull()
                        if (i > 0 && n != null) {
                            val u = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, n)
                            dataColumn(ctx, u)?.let { return File(it) }
                        }
                    }
                }
            }
            dataColumn(ctx, uri)?.let { return File(it) }
        } catch (_: Throwable) {
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun dataColumn(ctx: Context, u: Uri): String? = try {
        ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null
        }
    } catch (_: Throwable) {
        null
    }

    /** Lista os arquivos de uma pasta pelo índice do Android (MediaStore), sem entrar nas subpastas. */
    @Suppress("DEPRECATION")
    fun listViaMediaStore(ctx: Context, dir: File): List<File> {
        val out = ArrayList<File>()
        try {
            val uri = MediaStore.Files.getContentUri("external")
            val base = dir.path.trimEnd('/') + "/"
            ctx.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns._ID), MediaStore.MediaColumns.DATA + " LIKE ?",
                arrayOf(base.replace("_", "\\_").replace("%", "\\%") + "%"), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(0) ?: continue
                    if (path.length > base.length && path.indexOf('/', base.length) < 0) {
                        out.add(File(path))
                        uriMap[path] = ContentUris.withAppendedId(uri, c.getLong(1))
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun hasAllFilesAccess(ctx: Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- tamanho e orientação

    private fun orientation(f: File): Int = try {
        // HEIC/HEIF: o Android já entrega a foto na posição certa; girar de novo a deixaria deitada
        if (f.name.lowercase().let { it.endsWith(".heic") || it.endsWith(".heif") || it.endsWith(".hif") }) 0
        else when (android.media.ExifInterface(f.path).getAttributeInt(
            android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL
        )) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90, android.media.ExifInterface.ORIENTATION_TRANSPOSE -> 90
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
            android.media.ExifInterface.ORIENTATION_ROTATE_270, android.media.ExifInterface.ORIENTATION_TRANSVERSE -> 270
            else -> 0
        }
    } catch (_: Throwable) {
        0
    }

    private fun svgOriginal(svg: SVG): FloatArray {
        var w = svg.documentWidth
        var h = svg.documentHeight
        if (w <= 0f || h <= 0f) {
            val vb = svg.documentViewBox
            if (vb != null && vb.width() > 0f && vb.height() > 0f) {
                w = vb.width()
                h = vb.height()
            } else {
                w = 1000f
                h = 1000f
            }
        }
        return floatArrayOf(w, h)
    }

    /** Tamanho com que a foto aparece (já com a orientação); SVG: tamanho de referência (a maior lado = 2000). */
    fun size(f0: File): IntArray? {
        val f = resolve(f0)
        try {
            if (isSvg(f)) {
                val svg = FileInputStream(f).use { SVG.getFromInputStream(it) }
                val o = svgOriginal(svg)
                val k = 2000f / maxOf(o[0], o[1])
                return intArrayOf(Math.round(o[0] * k).coerceAtLeast(1), Math.round(o[1] * k).coerceAtLeast(1))
            }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return null
            val r = if (f.name.lowercase().let { it.endsWith(".gif") }) 0 else orientation(f)
            return if (r == 90 || r == 270) intArrayOf(o.outHeight, o.outWidth) else intArrayOf(o.outWidth, o.outHeight)
        } catch (_: Throwable) {
            return null
        }
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
        if (r !== b) b.recycle()
        return r
    }

    // ---------------------------------------------------------------- desenho

    private fun renderSvg(f: File, docW: Int, docH: Int, rect: RectF?, outW: Int, outH: Int): Bitmap? {
        val svg = FileInputStream(f).use { SVG.getFromInputStream(it) }
        val o = svgOriginal(svg)
        if (svg.documentViewBox == null) svg.setDocumentViewBox(0f, 0f, o[0], o[1])
        svg.setDocumentWidth(docW.toFloat())
        svg.setDocumentHeight(docH.toFloat())
        val b = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.WHITE)
        val c = Canvas(b)
        if (rect != null) {
            c.scale(outW / rect.width(), outH / rect.height())
            c.translate(-rect.left, -rect.top)
        }
        svg.renderToCanvas(c)
        return b
    }

    /** A foto inteira reduzida para cerca de [renderW] pixels de largura. */
    fun decodeSized(f0: File, renderW: Int, sz: IntArray): Bitmap? {
        val f = resolve(f0)
        try {
            if (isSvg(f)) {
                val w = renderW.coerceAtLeast(1)
                val h = (w.toLong() * sz[1] / sz[0]).toInt().coerceAtLeast(1)
                return renderSvg(f, w, h, null, w, h)
            }
            val b0 = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, b0)
            if (b0.outWidth <= 0) {
                lastError = "sem tamanho em ${f.path} (existe=${f.exists()}, legível=${f.canRead()}, bytes=${f.length()})"
                return null
            }
            val rot = if (f.name.lowercase().endsWith(".gif")) 0 else orientation(f)
            val dispW = if (rot == 90 || rot == 270) b0.outHeight else b0.outWidth
            var sample = 1
            while (dispW / (sample * 2) >= renderW) sample *= 2
            val o = BitmapFactory.Options().apply { inSampleSize = sample }
            val b = BitmapFactory.decodeFile(f.path, o)
            if (b == null) {
                lastError = "não leu ${f.path} (existe=${f.exists()}, legível=${f.canRead()}, bytes=${f.length()}, largura=${b0.outWidth})"
                return null
            }
            return rotate(b, rot)
        } catch (e: Throwable) {
            lastError = "${f.path}: $e"
            return null
        }
    }

    /**
     * Um pedaço da foto em resolução máxima. [r] é o trecho na escala de [sz] (tamanho da foto com orientação);
     * o resultado tem cerca de [outW] x [outH] pixels.
     */
    fun decodeRegion(f0: File, sz: IntArray, r: RectF, outW: Int, outH: Int): Bitmap? {
        val f = resolve(f0)
        try {
            if (outW < 1 || outH < 1) return null
            if (isSvg(f)) return renderSvg(f, sz[0], sz[1], r, outW, outH)
            if (f.name.lowercase().endsWith(".gif")) return null
            val rot = orientation(f)
            val dec = BitmapRegionDecoder.newInstance(f.path, false) ?: return null
            try {
                val rw = dec.width
                val rh = dec.height
                val dw = if (rot == 90 || rot == 270) rh else rw // largura/altura com orientação
                val dh = if (rot == 90 || rot == 270) rw else rh
                val sx = dw.toFloat() / sz[0]
                val sy = dh.toFloat() / sz[1]
                val l = (r.left * sx).toInt().coerceIn(0, dw - 1)
                val t = (r.top * sy).toInt().coerceIn(0, dh - 1)
                val rr = Math.ceil((r.right * sx).toDouble()).toInt().coerceIn(l + 1, dw)
                val bb = Math.ceil((r.bottom * sy).toDouble()).toInt().coerceIn(t + 1, dh)
                // trecho na foto "crua" (sem girar)
                val raw = when (rot) {
                    90 -> Rect(t, rh - rr, bb, rh - l)
                    270 -> Rect(rw - bb, l, rw - t, rr)
                    180 -> Rect(rw - rr, rh - bb, rw - l, rh - t)
                    else -> Rect(l, t, rr, bb)
                }
                val scale = outW.toFloat() / (rr - l)
                var sample = 1
                while (scale <= 1f / (sample * 2)) sample *= 2
                val o = BitmapFactory.Options().apply { inSampleSize = sample }
                val b = dec.decodeRegion(raw, o) ?: return null
                return rotate(b, rot)
            } finally {
                dec.recycle()
            }
        } catch (_: Throwable) {
            return null
        }
    }
}
