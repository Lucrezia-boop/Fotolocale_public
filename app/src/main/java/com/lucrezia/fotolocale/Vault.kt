package com.lucrezia.fotolocale

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The vault backs album locking. When an album is locked, its files are moved
 * out of the shared media store into this app-private directory
 * (context.filesDir/vault). Private storage is unreadable by every other app
 * on the phone, which is the same mechanism Google Photos' Locked Folder
 * uses. Unlocking restores the files to the system gallery.
 */
data class VaultAlbum(val id: String, val title: String)

data class VaultItem(
    val lid: Long,            // negative, unique
    val albumId: String,
    val name: String,
    val mime: String,
    val dateAddedSec: Long,
    val size: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val relPath: String,      // original MediaStore relative path, for restore
    val fileName: String      // file name inside the vault dir
)

data class VaultData(
    val albums: List<VaultAlbum> = emptyList(),
    val items: List<VaultItem> = emptyList(),
    val nextLid: Long = -1L
)

/** Live progress of a vault transfer: one bar, bytes, percent, object count. */
data class TransferState(
    val label: String,
    val bytesDone: Long,
    val bytesTotal: Long,
    val itemsDone: Int,
    val itemsTotal: Int
) {
    val fraction: Float
        get() = when {
            bytesTotal > 0L -> (bytesDone.toDouble() / bytesTotal).toFloat().coerceIn(0f, 1f)
            itemsTotal > 0 -> (itemsDone.toFloat() / itemsTotal).coerceIn(0f, 1f)
            else -> 0f
        }
}

typealias ProgressFn = (bytesDone: Long, bytesTotal: Long, itemsDone: Int, itemsTotal: Int) -> Unit

object Vault {

    private const val FILE_NAME = "vault.json"
    private const val CHUNK = 512 * 1024

    fun dir(context: Context): File =
        File(context.filesDir, "vault").apply { mkdirs() }

    fun VaultItem.toMediaItem(context: Context): MediaItem = MediaItem(
        id = lid,
        uri = Uri.fromFile(File(dir(context), fileName)),
        isVideo = mime.startsWith("video"),
        name = name,
        dateAddedSec = dateAddedSec,
        size = size,
        width = width,
        height = height,
        durationMs = durationMs,
        bucket = albumId,
        mime = mime,
        relPath = relPath,
        isPrivate = true
    )

    // ------------------------------------------------------------ persistence

    fun load(context: Context): VaultData {
        val f = context.getFileStreamPath(FILE_NAME)
        if (f == null || !f.exists()) return VaultData()
        return try {
            val o = JSONObject(f.readText())
            val albums = ArrayList<VaultAlbum>()
            o.optJSONArray("albums")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val a = arr.getJSONObject(i)
                    albums.add(VaultAlbum(a.getString("id"), a.getString("title")))
                }
            }
            val items = ArrayList<VaultItem>()
            o.optJSONArray("items")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val it = arr.getJSONObject(i)
                    items.add(
                        VaultItem(
                            lid = it.getLong("lid"),
                            albumId = it.getString("albumId"),
                            name = it.optString("name"),
                            mime = it.optString("mime"),
                            dateAddedSec = it.optLong("dateAddedSec"),
                            size = it.optLong("size"),
                            width = it.optInt("width"),
                            height = it.optInt("height"),
                            durationMs = it.optLong("durationMs"),
                            relPath = it.optString("relPath"),
                            fileName = it.getString("fileName")
                        )
                    )
                }
            }
            VaultData(albums, items, o.optLong("nextLid", -1L))
        } catch (e: Exception) {
            VaultData()
        }
    }

    fun save(context: Context, v: VaultData) {
        try {
            val root = JSONObject()
            root.put("nextLid", v.nextLid)
            root.put("albums", JSONArray().also { arr ->
                v.albums.forEach { a ->
                    arr.put(JSONObject().apply {
                        put("id", a.id)
                        put("title", a.title)
                    })
                }
            })
            root.put("items", JSONArray().also { arr ->
                v.items.forEach { it2 ->
                    arr.put(JSONObject().apply {
                        put("lid", it2.lid)
                        put("albumId", it2.albumId)
                        put("name", it2.name)
                        put("mime", it2.mime)
                        put("dateAddedSec", it2.dateAddedSec)
                        put("size", it2.size)
                        put("width", it2.width)
                        put("height", it2.height)
                        put("durationMs", it2.durationMs)
                        put("relPath", it2.relPath)
                        put("fileName", it2.fileName)
                    })
                }
            })
            context.openFileOutput(FILE_NAME, Context.MODE_PRIVATE).use {
                it.write(root.toString().toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            // best-effort persistence
        }
    }

    // ------------------------------------------------------------ operations
    // All functions below do blocking IO; call them from Dispatchers.IO.

    private fun extFor(name: String, mime: String): String {
        val fromName = name.substringAfterLast('.', "")
        if (fromName.length in 1..5) return fromName.lowercase()
        return when {
            mime.contains("png") -> "png"
            mime.contains("gif") -> "gif"
            mime.contains("webp") -> "webp"
            mime.startsWith("video") -> "mp4"
            else -> "jpg"
        }
    }

    /**
     * Copies the given MediaStore items into the vault. Returns the new vault
     * state, the lids created (for rollback), and the source uris that must
     * then be deleted from MediaStore via createDeleteRequest.
     */
    fun copyToVault(
        context: Context,
        vault: VaultData,
        albumId: String,
        albumTitle: String,
        items: List<MediaItem>,
        baseBytesDone: Long = 0L,
        baseBytesTotal: Long = -1L,
        baseItemsDone: Int = 0,
        baseItemsTotal: Int = -1,
        onProgress: ProgressFn = { _, _, _, _ -> }
    ): Triple<VaultData, List<Long>, List<Uri>> {
        var next = vault.nextLid
        val newItems = ArrayList<VaultItem>()
        val newLids = ArrayList<Long>()
        val movedUris = ArrayList<Uri>()
        val d = dir(context)

        // Identity guard against double-hiding. If an item with the same name
        // and byte size already sits in this vault album, the copy phase of
        // the move already happened (for example an interrupted or re-offered
        // sweep): never copy it again. Its original is still queued for the
        // delete phase, which completes the interrupted move instead of
        // duplicating it.
        val already = vault.items
            .filter { it.albumId == albumId }
            .map { it.name to it.size }
            .toHashSet()

        val bytesTotal = if (baseBytesTotal >= 0) baseBytesTotal
        else items.filterNot { it.isPrivate }.sumOf { it.size }
        val itemsTotal = if (baseItemsTotal >= 0) baseItemsTotal
        else items.count { !it.isPrivate }
        var bytesDone = baseBytesDone
        var itemsDone = baseItemsDone

        items.forEach { m ->
            if (m.isPrivate) return@forEach
            if ((m.name to m.size) in already) {
                movedUris.add(m.uri)
                bytesDone += m.size
                itemsDone += 1
                onProgress(bytesDone, bytesTotal, itemsDone, itemsTotal)
                return@forEach
            }
            val lid = next
            val fileName = "v$lid.${extFor(m.name, m.mime)}".replace("-", "m")
            try {
                context.contentResolver.openInputStream(m.uri)?.use { input ->
                    File(d, fileName).outputStream().use { output ->
                        val buf = ByteArray(CHUNK)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            bytesDone += read
                            onProgress(bytesDone, bytesTotal, itemsDone, itemsTotal)
                        }
                    }
                } ?: return@forEach
            } catch (e: Exception) {
                return@forEach
            }
            itemsDone += 1
            onProgress(bytesDone, bytesTotal, itemsDone, itemsTotal)
            newItems.add(
                VaultItem(
                    lid = lid,
                    albumId = albumId,
                    name = m.name,
                    mime = m.mime,
                    dateAddedSec = m.dateAddedSec,
                    size = m.size,
                    width = m.width,
                    height = m.height,
                    durationMs = m.durationMs,
                    relPath = m.relPath,
                    fileName = fileName
                )
            )
            newLids.add(lid)
            movedUris.add(m.uri)
            next -= 1
        }

        val albums = if (vault.albums.any { it.id == albumId }) vault.albums
        else vault.albums + VaultAlbum(albumId, albumTitle)

        return Triple(
            VaultData(albums, vault.items + newItems, next),
            newLids,
            movedUris
        )
    }

    /** Deletes vault files and entries; album entries with no items left are pruned. */
    fun removeItems(context: Context, vault: VaultData, lids: List<Long>): VaultData {
        val lidSet = lids.toSet()
        val d = dir(context)
        vault.items.filter { it.lid in lidSet }.forEach {
            File(d, it.fileName).delete()
        }
        val remaining = vault.items.filterNot { it.lid in lidSet }
        val albums = vault.albums.filter { a -> remaining.any { it.albumId == a.id } }
        return vault.copy(albums = albums, items = remaining)
    }

    /**
     * Reassigns hidden items to another locked album. No file moves: the
     * items stay in the vault and only change which album they belong to.
     */
    fun reassign(
        vault: VaultData,
        lids: List<Long>,
        albumId: String,
        albumTitle: String,
        relPath: String
    ): VaultData {
        val set = lids.toSet()
        val items = vault.items.map {
            if (it.lid in set) it.copy(albumId = albumId, relPath = relPath) else it
        }
        val withTarget = if (vault.albums.any { it.id == albumId }) vault.albums
        else vault.albums + VaultAlbum(albumId, albumTitle)
        val albums = withTarget.filter { a -> items.any { it.albumId == a.id } }
        return vault.copy(albums = albums, items = items)
    }

    /** Deletes an entire vault album with all its hidden files. */
    fun removeAlbum(context: Context, vault: VaultData, albumId: String): VaultData {
        val lids = vault.items.filter { it.albumId == albumId }.map { it.lid }
        val cleared = removeItems(context, vault, lids)
        return cleared.copy(albums = cleared.albums.filterNot { it.id == albumId })
    }

    /**
     * Moves the given hidden items back into the system gallery (MediaStore),
     * restoring the original folder where possible. With [targetRelPath] set,
     * items go to exactly that folder and nowhere else: an item the folder
     * refuses stays hidden rather than landing somewhere unexpected. Returns
     * the vault without the successfully restored items (albums pruned when
     * emptied).
     */
    fun restoreItems(
        context: Context,
        vault: VaultData,
        toRestore: List<VaultItem>,
        onProgress: ProgressFn = { _, _, _, _ -> },
        targetRelPath: String? = null
    ): VaultData {
        val d = dir(context)
        val restored = ArrayList<Long>()
        val bytesTotal = toRestore.sumOf { File(d, it.fileName).length() }
        val itemsTotal = toRestore.size
        var bytesDone = 0L
        var itemsDone = 0

        toRestore.forEach { item ->
            val src = File(d, item.fileName)
            if (!src.exists()) {
                restored.add(item.lid)
                itemsDone += 1
                onProgress(bytesDone, bytesTotal, itemsDone, itemsTotal)
                return@forEach
            }
            val isVideo = item.mime.startsWith("video")
            val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val fallback = if (isVideo) "Movies/Fotolocale" else "Pictures/Fotolocale"

            fun tryInsert(relPath: String): Uri? = try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, item.name.ifBlank { src.name })
                    put(MediaStore.MediaColumns.MIME_TYPE, item.mime.ifBlank { "image/jpeg" })
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                context.contentResolver.insert(collection, values)
            } catch (e: Exception) {
                null
            }

            val target = if (targetRelPath != null) tryInsert(targetRelPath)
            else (if (item.relPath.isNotBlank()) tryInsert(item.relPath) else null)
                ?: tryInsert(fallback)
            if (target == null) {
                itemsDone += 1
                onProgress(bytesDone, bytesTotal, itemsDone, itemsTotal)
                return@forEach
            }

            try {
                context.contentResolver.openOutputStream(target)?.use { out ->
                    src.inputStream().use { input ->
                        val buf = ByteArray(CHUNK)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            out.write(buf, 0, read)
                            bytesDone += read
                            onProgress(bytesDone, bytesTotal, itemsDone, itemsTotal)
                        }
                    }
                } ?: return@forEach
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                context.contentResolver.update(target, done, null, null)
                src.delete()
                restored.add(item.lid)
            } catch (e: Exception) {
                try { context.contentResolver.delete(target, null, null) } catch (e2: Exception) { }
            }
            itemsDone += 1
            onProgress(bytesDone, bytesTotal, itemsDone, itemsTotal)
        }

        val restoredSet = restored.toSet()
        val remaining = vault.items.filterNot { it.lid in restoredSet }
        val albums = vault.albums.filter { a -> remaining.any { it.albumId == a.id } }
        return vault.copy(albums = albums, items = remaining)
    }

    /** Restores one album's hidden items. */
    fun restore(
        context: Context,
        vault: VaultData,
        albumId: String,
        onProgress: ProgressFn = { _, _, _, _ -> }
    ): VaultData = restoreItems(context, vault, vault.items.filter { it.albumId == albumId }, onProgress)

    /** Restores every hidden item of every locked album. */
    fun restoreAll(
        context: Context,
        vault: VaultData,
        onProgress: ProgressFn = { _, _, _, _ -> }
    ): VaultData = restoreItems(context, vault, vault.items, onProgress)

    /** Saves an edited copy of a hidden item as a new hidden item in the same album. */
    fun addCopy(context: Context, vault: VaultData, source: MediaItem, bmp: Bitmap): VaultData? {
        return try {
            val lid = vault.nextLid
            val fileName = "v${lid}.jpg".replace("-", "m")
            val f = File(dir(context), fileName)
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            val base = source.name.substringBeforeLast('.').ifBlank { "IMG" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val item = VaultItem(
                lid = lid,
                albumId = source.bucket,
                name = "${base}_edit_$stamp.jpg",
                mime = "image/jpeg",
                dateAddedSec = System.currentTimeMillis() / 1000,
                size = f.length(),
                width = bmp.width,
                height = bmp.height,
                durationMs = 0L,
                relPath = source.relPath,
                fileName = fileName
            )
            vault.copy(items = vault.items + item, nextLid = lid - 1)
        } catch (e: Exception) {
            null
        }
    }

    /** Saves a rendered video edit as a new hidden item in the same album. */
    fun addVideoCopy(
        context: Context,
        vault: VaultData,
        source: MediaItem,
        rendered: File,
        w: Int,
        h: Int,
        durMs: Long
    ): VaultData? {
        return try {
            val lid = vault.nextLid
            val fileName = "v${lid}.mp4".replace("-", "m")
            val f = File(dir(context), fileName)
            rendered.copyTo(f, overwrite = true)
            val base = source.name.substringBeforeLast('.').ifBlank { "VID" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val item = VaultItem(
                lid = lid,
                albumId = source.bucket,
                name = "${base}_edit_$stamp.mp4",
                mime = "video/mp4",
                dateAddedSec = System.currentTimeMillis() / 1000,
                size = f.length(),
                width = w,
                height = h,
                durationMs = durMs,
                relPath = source.relPath,
                fileName = fileName
            )
            vault.copy(items = vault.items + item, nextLid = lid - 1)
        } catch (e: Exception) {
            null
        }
    }

    /** Replaces a hidden video's file with a rendered edit (the app owns it). */
    fun overwriteVideoPrivate(
        context: Context,
        vault: VaultData,
        item: MediaItem,
        rendered: File,
        w: Int,
        h: Int,
        durMs: Long
    ): VaultData? {
        return try {
            val vi = vault.items.firstOrNull { it.lid == item.id } ?: return null
            val f = File(dir(context), vi.fileName)
            rendered.copyTo(f, overwrite = true)
            vault.copy(items = vault.items.map {
                if (it.lid == vi.lid) it.copy(
                    size = f.length(), width = w, height = h,
                    durationMs = durMs, mime = "video/mp4"
                ) else it
            })
        } catch (e: Exception) {
            null
        }
    }

    /** Overwrites a hidden item's file directly (no system dialog needed: the app owns it). */
    fun writePrivate(item: MediaItem, bmp: Bitmap): Boolean = try {
        val path = item.uri.path ?: return false
        val fmt = if (item.mime.contains("png")) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        File(path).outputStream().use { bmp.compress(fmt, 95, it) }
        true
    } catch (e: Exception) {
        false
    }
}
