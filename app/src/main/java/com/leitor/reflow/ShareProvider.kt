package com.leitor.reflow

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * Entrega um arquivo local a outros aplicativos (botão Compartilhar). Não é exportado: só recebe acesso
 * quem ganha a permissão de leitura junto com o endereço enviado pelo app.
 */
class ShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun fileOf(uri: Uri): File? {
        val p = uri.getQueryParameter("p") ?: return null
        val ctx = context ?: return null
        return try {
            val f = File(p).canonicalFile
            val data = File(ctx.applicationInfo.dataDir).canonicalPath
            val cache = ctx.cacheDir.canonicalPath
            // dados privados do app nunca saem; só a pasta de cache (cópias temporárias)
            if (f.path.startsWith(data) && !f.path.startsWith(cache)) null else if (f.isFile) f else null
        } catch (_: Exception) {
            null
        }
    }

    private fun nameOf(uri: Uri, f: File): String = uri.getQueryParameter("n")?.takeIf { it.isNotBlank() } ?: f.name

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? {
        val f = fileOf(uri) ?: return null
        val cols: Array<String> = projection?.map { it }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        val row = arrayOfNulls<Any>(cols.size)
        for ((i, k) in cols.withIndex()) {
            row[i] = when (k) {
                OpenableColumns.DISPLAY_NAME -> nameOf(uri, f)
                OpenableColumns.SIZE -> f.length()
                else -> null
            }
        }
        c.addRow(row)
        return c
    }

    override fun getType(uri: Uri): String? {
        val f = fileOf(uri) ?: return null
        val ext = nameOf(uri, f).substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val f = fileOf(uri) ?: throw FileNotFoundException("arquivo indisponível")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
