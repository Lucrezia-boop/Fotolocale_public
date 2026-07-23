package com.lucrezia.fotolocale

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only bridge into the vault for Specula.
 *
 * The provider is exported but guarded by the VAULT_BRIDGE permission with
 * protectionLevel="signature": Android grants that permission only to apps
 * signed with the same key as Fotolocale, which in practice is Specula built
 * from the sibling repo with the same committed keystore. To every other app
 * on the phone the vault stays exactly as invisible as before; this provider
 * refuses them at the OS level before a single line of this code runs.
 *
 * Contract:
 *   content://com.lucrezia.fotolocale.vaultbridge/items
 *       query() -> one row per hidden item:
 *       lid, albumId, albumTitle, name, mime, size, dateAddedSec,
 *       durationMs, width, height
 *   content://com.lucrezia.fotolocale.vaultbridge/item/<lid>
 *       openFile("r") -> the hidden media file itself
 */
class VaultBridgeProvider : ContentProvider() {

    companion object {
        val COLUMNS = arrayOf(
            "lid", "albumId", "albumTitle", "name", "mime",
            "size", "dateAddedSec", "durationMs", "width", "height"
        )
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        // "/albums": which albums are locked, so Specula can offer to hide a
        // fresh recording immediately after saving it.
        if (uri.pathSegments.firstOrNull() == "albums") {
            val prefs = PrefsStore.load(ctx)
            val ac = MatrixCursor(arrayOf("albumId", "locked"))
            prefs.configs.forEach { (id, cfg) ->
                if (cfg.locked) ac.addRow(arrayOf(id, 1))
            }
            return ac
        }
        if (uri.pathSegments.firstOrNull() != "items") return null
        val vault = Vault.load(ctx)
        val titles = vault.albums.associate { it.id to it.title }
        val cursor = MatrixCursor(COLUMNS)
        vault.items.forEach { it ->
            cursor.addRow(
                arrayOf(
                    it.lid,
                    it.albumId,
                    titles[it.albumId] ?: it.albumId.removePrefix("bucket:"),
                    it.name,
                    it.mime,
                    it.size,
                    it.dateAddedSec,
                    it.durationMs,
                    it.width,
                    it.height
                )
            )
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Vault bridge is read-only")
        val ctx = context ?: throw FileNotFoundException("no context")
        val segs = uri.pathSegments
        if (segs.size != 2 || segs[0] != "item") throw FileNotFoundException(uri.toString())
        val lid = segs[1].toLongOrNull() ?: throw FileNotFoundException(uri.toString())
        val item = Vault.load(ctx).items.firstOrNull { it.lid == lid }
            ?: throw FileNotFoundException("no vault item $lid")
        val f = File(Vault.dir(ctx), item.fileName)
        if (!f.exists()) throw FileNotFoundException(f.name)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? {
        val segs = uri.pathSegments
        return if (segs.size == 2 && segs[0] == "item") {
            val lid = segs[1].toLongOrNull() ?: return null
            context?.let { ctx ->
                Vault.load(ctx).items.firstOrNull { it.lid == lid }?.mime
            }
        } else {
            "vnd.android.cursor.dir/vnd.fotolocale.vaultitem"
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Vault bridge is read-only")

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("Vault bridge is read-only")

    override fun delete(
        uri: Uri, selection: String?, selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("Vault bridge is read-only")
}
