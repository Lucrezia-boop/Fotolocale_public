package com.lucrezia.fotolocale

import android.app.Application
import android.content.ContentValues
import android.database.ContentObserver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lucrezia.fotolocale.Vault.toMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppViewModel(app: Application) : AndroidViewModel(app) {

    var media by mutableStateOf<List<MediaItem>>(emptyList())
        private set

    var prefs by mutableStateOf(PrefsStore.load(app))
        private set

    var vault by mutableStateOf(Vault.load(app))
        private set

    var vaultMedia by mutableStateOf<List<MediaItem>>(emptyList())
        private set

    var permissionGranted by mutableStateOf(false)
        private set

    /**
     * Remembered scroll position for each grid, so returning from a photo or
     * an album lands where it was left instead of snapped back to the top.
     *
     * The grid leaves composition entirely when a viewer or album opens on top
     * of it (only the topmost screen is drawn), which discards any state held
     * inside the composable. Parking the LazyGridState here, on the view model
     * that outlives navigation, is what carries the position across. Keyed by
     * album id, with a fixed key for the home list, so each grid keeps its own
     * place. These are pure UI scratch state and are deliberately not persisted.
     */
    private val gridStates = mutableMapOf<String, androidx.compose.foundation.lazy.grid.LazyGridState>()

    fun gridStateFor(key: String): androidx.compose.foundation.lazy.grid.LazyGridState =
        gridStates.getOrPut(key) { androidx.compose.foundation.lazy.grid.LazyGridState() }

    /**
     * The media id a grid should reveal on its next composition, set when the
     * viewer closes. Swiping through the pager and pressing back should land on
     * the item actually left on, not the one first opened, so the viewer
     * records where it ended here and the grid consumes it once. Null means no
     * pending alignment; the grid keeps its remembered scroll position instead.
     */
    var gridReturnTarget by mutableStateOf<Long?>(null)
        private set

    fun requestGridReveal(mediaId: Long) {
        gridReturnTarget = mediaId
    }

    fun consumeGridReveal(): Long? {
        val t = gridReturnTarget
        gridReturnTarget = null
        return t
    }

    /** A single item opened from outside the app (Open With), never persisted. */
    var externalItem by mutableStateOf<MediaItem?>(null)

    /** True while quick background work runs (rescans, small deletes). */
    var busy by mutableStateOf(false)
        private set

    /** Non-null while a large file transfer runs; drives the progress overlay. */
    var transfer by mutableStateOf<TransferState?>(null)
        private set

    private var rescanJob: Job? = null
    private var declinedSweep: Set<Long> = emptySet()

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            scheduleRescan()
        }
    }

    init {
        vaultMedia = vault.items.map { it.toMediaItem(app) }
        migrateLegacyUserAlbums()
        getApplication<Application>().contentResolver.registerContentObserver(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), true, observer
        )
    }

    override fun onCleared() {
        getApplication<Application>().contentResolver.unregisterContentObserver(observer)
    }

    /**
     * v1.1 user albums were virtual (id lists). v1.2 albums are folder-backed.
     * Old user albums become planned folders; their vault/config keys move to
     * the folder id so locked content stays reachable.
     */
    private fun migrateLegacyUserAlbums() {
        if (prefs.userAlbums.isEmpty()) return
        var p = prefs
        var v = vault
        prefs.userAlbums.forEach { ua ->
            val newId = "bucket:${ua.name}"
            fun <T> remap(m: Map<String, T>): Map<String, T> =
                m.mapKeys { if (it.key == ua.id) newId else it.key }
            p = p.copy(
                configs = remap(p.configs),
                sorts = remap(p.sorts),
                filters = remap(p.filters),
                renames = remap(p.renames),
                planned = (p.planned + ua.name).distinct()
            )
            v = v.copy(
                albums = v.albums.map { if (it.id == ua.id) it.copy(id = newId) else it },
                items = v.items.map { if (it.albumId == ua.id) it.copy(albumId = newId) else it }
            )
        }
        p = p.copy(userAlbums = emptyList())
        update(p)
        commitVault(v)
    }

    /**
     * The one place any screen resolves a media id. The scanned library and
     * the vault are joined by the item opened from another app, which belongs
     * to neither list but has to be editable and deletable all the same.
     */
    fun findItem(id: Long): MediaItem? =
        if (id == EXTERNAL_ITEM_ID) externalItem
        else (media + vaultMedia).firstOrNull { it.id == id }

    fun onPermission(granted: Boolean) {
        val was = permissionGranted
        permissionGranted = granted
        if (granted && (!was || media.isEmpty())) rescan()
    }

    fun rescan() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    MediaRepository.scan(getApplication())
                } catch (e: Exception) {
                    emptyList()
                }
            }
            media = result
        }
    }

    private fun scheduleRescan() {
        rescanJob?.cancel()
        rescanJob = viewModelScope.launch {
            delay(800)
            if (permissionGranted) rescan()
        }
    }

    /**
     * Removes items from the in-memory index the instant the system confirms
     * their deletion, before the asynchronous rescan lands. Without this, a
     * just-locked album still appears to contain its originals for a moment,
     * and the auto-sweep offered to "hide" those ghosts: confirming it copied
     * every file into the vault a second time. That was the doubling bug.
     */
    private fun dropFromMedia(ids: Set<Long>) {
        if (ids.isEmpty()) return
        media = media.filterNot { it.id in ids }
    }

    // ------------------------------------------------------------ prefs

    private fun update(p: AppPrefs) {
        prefs = p
        PrefsStore.save(getApplication(), p)
    }

    private fun commitVault(v: VaultData) {
        vault = v
        vaultMedia = v.items.map { it.toMediaItem(getApplication()) }
        Vault.save(getApplication(), v)
    }

    private fun progressFn(label: String): ProgressFn = { bd, bt, id, it2 ->
        transfer = TransferState(label, bd, bt, id, it2)
    }

    fun setConfig(albumId: String, cfg: AlbumConfig) =
        update(prefs.copy(configs = prefs.configs + (albumId to cfg)))

    fun setSort(albumId: String, rules: List<SortRule>) =
        update(prefs.copy(sorts = prefs.sorts + (albumId to rules)))

    fun clearSort(albumId: String) =
        update(prefs.copy(sorts = prefs.sorts - albumId))

    fun sortRulesFor(albumId: String): List<SortRule> =
        prefs.sorts[albumId] ?: prefs.sorts[GLOBAL_ID] ?: defaultRules()

    fun setFilter(albumId: String, types: Set<String>) = update(
        prefs.copy(
            filters = if (types.isEmpty()) prefs.filters - albumId
            else prefs.filters + (albumId to types.toList())
        )
    )

    fun filterFor(albumId: String): Set<String> =
        (prefs.filters[albumId] ?: prefs.filters[GLOBAL_ID])?.toSet() ?: emptySet()

    fun setPalette(p: PaletteSpec) = update(prefs.copy(palette = p))

    fun setRename(albumId: String, name: String) =
        update(prefs.copy(renames = prefs.renames + (albumId to name)))

    /** Creates a folder-backed album; the folder materializes when items move in. */
    fun createAlbum(name: String) =
        update(prefs.copy(planned = (prefs.planned + name.trim()).distinct()))

    fun removePlanned(name: String) =
        update(prefs.copy(planned = prefs.planned - name))

    fun isSectionCollapsed(key: String): Boolean = key in prefs.collapsed

    fun toggleSection(key: String) = update(
        prefs.copy(
            collapsed = if (key in prefs.collapsed) prefs.collapsed - key
            else prefs.collapsed + key
        )
    )

    /** Removes every trace of an album's metadata (not its files). */
    fun removeAlbumMeta(albumId: String) {
        val name = albumId.removePrefix("bucket:")
        update(
            prefs.copy(
                planned = prefs.planned - name,
                configs = prefs.configs - albumId,
                sorts = prefs.sorts - albumId,
                filters = prefs.filters - albumId,
                renames = prefs.renames - albumId
            )
        )
    }

    // ------------------------------------------------------------ physical move

    /**
     * Physically moves a selection into another folder album.
     *
     * Public items get their MediaStore RELATIVE_PATH rewritten (one system
     * confirmation). Hidden items leave the vault one by one, without
     * unlocking their album: into an unlocked album they are written straight
     * into its folder and become visible again; into another locked album
     * they only change album inside the vault and stay hidden. The source
     * album keeps its lock and everything else in it.
     *
     * onDone(moved, failed, cancelled): cancelled = the system dialog for the
     * public part was dismissed; hidden items already moved stay moved.
     */
    fun moveItems(
        items: List<MediaItem>,
        targetAlbumId: String,
        targetTitle: String,
        targetRelPath: String,
        requestWrite: (List<Uri>, (Boolean) -> Unit) -> Unit,
        onDone: (Int, Int, Boolean) -> Unit
    ) {
        val priv = items.filter { it.isPrivate && it.bucket != targetAlbumId }
        val pub = items.filterNot { it.isPrivate }
        val targetLocked = prefs.configs[targetAlbumId]?.locked == true
        viewModelScope.launch {
            val app = getApplication<Application>()
            var movedHidden = 0
            var failedHidden = 0
            if (priv.isNotEmpty()) {
                val lids = priv.map { it.id }.toSet()
                val chosen = vault.items.filter { it.lid in lids }
                if (targetLocked) {
                    commitVault(Vault.reassign(vault, chosen.map { it.lid }, targetAlbumId, targetTitle, targetRelPath))
                    movedHidden = chosen.size
                } else {
                    transfer = TransferState("Moving out of the vault", 0, 0, 0, chosen.size)
                    val nv = withContext(Dispatchers.IO) {
                        Vault.restoreItems(
                            app, vault, chosen,
                            progressFn("Moving out of the vault"),
                            targetRelPath = targetRelPath
                        )
                    }
                    val left = nv.items.map { it.lid }.toSet()
                    movedHidden = chosen.count { it.lid !in left }
                    failedHidden = chosen.size - movedHidden
                    commitVault(nv)
                    transfer = null
                    rescan()
                }
            }
            if (pub.isEmpty()) {
                onDone(movedHidden, failedHidden, false)
                return@launch
            }
            requestWrite(pub.map { it.uri }) { ok ->
                if (!ok) {
                    onDone(movedHidden, failedHidden, true)
                } else {
                    viewModelScope.launch {
                        transfer = TransferState("Moving to album", 0, 0, 0, pub.size)
                        var moved = 0
                        val resolver = app.contentResolver
                        withContext(Dispatchers.IO) {
                            pub.forEachIndexed { i, m ->
                                try {
                                    val values = ContentValues().apply {
                                        put(MediaStore.MediaColumns.RELATIVE_PATH, targetRelPath)
                                    }
                                    resolver.update(m.uri, values, null, null)
                                    moved += 1
                                } catch (e: Exception) {
                                    // name clash or invalid target for this media type
                                }
                                transfer = TransferState("Moving to album", 0, 0, i + 1, pub.size)
                            }
                        }
                        transfer = null
                        rescan()
                        onDone(movedHidden + moved, failedHidden + (pub.size - moved), false)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ vault

    fun lockAlbum(
        albumId: String,
        albumTitle: String,
        publicItems: List<MediaItem>,
        requestDelete: (List<Uri>, (Boolean) -> Unit) -> Unit,
        onDone: (Boolean) -> Unit
    ) {
        val cfg = prefs.configs[albumId] ?: AlbumConfig()
        if (publicItems.isEmpty()) {
            setConfig(albumId, cfg.copy(locked = true))
            onDone(true)
            return
        }
        viewModelScope.launch {
            val app = getApplication<Application>()
            transfer = TransferState("Moving into the vault", 0, 0, 0, publicItems.size)
            val (nv, newLids, uris) = withContext(Dispatchers.IO) {
                Vault.copyToVault(
                    app, vault, albumId, albumTitle, publicItems,
                    onProgress = progressFn("Moving into the vault")
                )
            }
            commitVault(nv)
            transfer = null
            requestDelete(uris) { ok ->
                viewModelScope.launch {
                    if (ok) {
                        dropFromMedia(publicItems.map { it.id }.toSet())
                        setConfig(albumId, cfg.copy(locked = true))
                        rescan()
                    } else {
                        busy = true
                        val rolled = withContext(Dispatchers.IO) {
                            Vault.removeItems(app, vault, newLids)
                        }
                        commitVault(rolled)
                        busy = false
                    }
                    onDone(ok)
                }
            }
        }
    }

    fun unlockAlbum(albumId: String, onDone: () -> Unit) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            transfer = TransferState("Restoring from the vault", 0, 0, 0, 0)
            val nv = withContext(Dispatchers.IO) {
                Vault.restore(app, vault, albumId, progressFn("Restoring from the vault"))
            }
            commitVault(nv)
            val cfg = prefs.configs[albumId] ?: AlbumConfig()
            setConfig(albumId, cfg.copy(locked = false))
            rescan()
            transfer = null
            onDone()
        }
    }

    /**
     * Restores every hidden item and unlocks every album whose vault content
     * fully left. onDone(stillLockedCount).
     */
    fun unlockAll(onDone: (Int) -> Unit) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            transfer = TransferState("Restoring all folders", 0, 0, 0, 0)
            val nv = withContext(Dispatchers.IO) {
                Vault.restoreAll(app, vault, progressFn("Restoring all folders"))
            }
            commitVault(nv)
            val remainingIds = nv.items.map { it.albumId }.toSet()
            val newConfigs = prefs.configs.mapValues { (id, cfg) ->
                if (cfg.locked && id !in remainingIds) cfg.copy(locked = false) else cfg
            }
            update(prefs.copy(configs = newConfigs))
            rescan()
            transfer = null
            onDone(newConfigs.count { it.value.locked })
        }
    }

    /** Public items sitting inside locked albums, waiting to be swept. */
    fun sweepPending(albums: List<AlbumRef>): List<Pair<AlbumRef, List<MediaItem>>> {
        if (!permissionGranted) return emptyList()
        val lockedIds = prefs.configs.filterValues { it.locked }.keys
        if (lockedIds.isEmpty()) return emptyList()
        return albums
            .filter { it.id in lockedIds && it.id != "all" && it.id != "videos" && it.id != VAULT_ID }
            .map { a -> a to a.items.filterNot { it.isPrivate } }
            .filter { it.second.isNotEmpty() }
    }

    fun isSweepDeclined(ids: Set<Long>): Boolean = ids == declinedSweep

    fun declineSweep(ids: Set<Long>) {
        declinedSweep = ids
    }

    /** Moves all pending items into the vault; one combined system confirmation. */
    fun runSweep(
        pending: List<Pair<AlbumRef, List<MediaItem>>>,
        requestDelete: (List<Uri>, (Boolean) -> Unit) -> Unit,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        if (transfer != null || busy || pending.isEmpty()) return
        val ids = pending.flatMap { p -> p.second.map { it.id } }.toSet()
        viewModelScope.launch {
            val app = getApplication<Application>()
            val itemsTotal = pending.sumOf { it.second.size }
            val bytesTotal = pending.sumOf { p -> p.second.sumOf { it.size } }
            transfer = TransferState("Moving into the vault", 0, bytesTotal, 0, itemsTotal)
            var v = vault
            val allLids = ArrayList<Long>()
            val allUris = ArrayList<Uri>()
            withContext(Dispatchers.IO) {
                var bytesDone = 0L
                var itemsDone = 0
                pending.forEach { (album, items) ->
                    val (nv, lids, uris) = Vault.copyToVault(
                        app, v, album.id, album.title, items,
                        baseBytesDone = bytesDone,
                        baseBytesTotal = bytesTotal,
                        baseItemsDone = itemsDone,
                        baseItemsTotal = itemsTotal,
                        onProgress = progressFn("Moving into the vault")
                    )
                    v = nv
                    allLids.addAll(lids)
                    allUris.addAll(uris)
                    bytesDone += items.sumOf { it.size }
                    itemsDone += items.size
                }
            }
            commitVault(v)
            transfer = null
            requestDelete(allUris) { ok ->
                viewModelScope.launch {
                    if (ok) {
                        dropFromMedia(ids)
                        declinedSweep = emptySet()
                        rescan()
                    } else {
                        declinedSweep = ids
                        busy = true
                        val rolled = withContext(Dispatchers.IO) {
                            Vault.removeItems(app, vault, allLids)
                        }
                        commitVault(rolled)
                        busy = false
                    }
                    onComplete?.invoke(ok)
                }
            }
        }
    }

    fun deleteVaultItems(lids: List<Long>, onDone: () -> Unit) {
        viewModelScope.launch {
            busy = true
            val app = getApplication<Application>()
            commitVault(withContext(Dispatchers.IO) { Vault.removeItems(app, vault, lids) })
            busy = false
            onDone()
        }
    }

    fun deleteVaultAlbum(albumId: String, onDone: () -> Unit) {
        viewModelScope.launch {
            busy = true
            val app = getApplication<Application>()
            commitVault(withContext(Dispatchers.IO) { Vault.removeAlbum(app, vault, albumId) })
            busy = false
            onDone()
        }
    }

    fun addVaultVideoCopy(
        source: MediaItem, rendered: java.io.File, w: Int, h: Int, durMs: Long,
        onDone: (Boolean) -> Unit
    ) {
        viewModelScope.launch {
            busy = true
            val app = getApplication<Application>()
            val nv = withContext(Dispatchers.IO) {
                Vault.addVideoCopy(app, vault, source, rendered, w, h, durMs)
            }
            if (nv != null) commitVault(nv)
            busy = false
            onDone(nv != null)
        }
    }

    fun overwriteVaultVideo(
        source: MediaItem, rendered: java.io.File, w: Int, h: Int, durMs: Long,
        onDone: (Boolean) -> Unit
    ) {
        viewModelScope.launch {
            busy = true
            val app = getApplication<Application>()
            val nv = withContext(Dispatchers.IO) {
                Vault.overwriteVideoPrivate(app, vault, source, rendered, w, h, durMs)
            }
            if (nv != null) commitVault(nv)
            busy = false
            onDone(nv != null)
        }
    }

    fun addVaultCopy(source: MediaItem, bmp: Bitmap, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            busy = true
            val app = getApplication<Application>()
            val nv = withContext(Dispatchers.IO) { Vault.addCopy(app, vault, source, bmp) }
            if (nv != null) commitVault(nv)
            busy = false
            onDone(nv != null)
        }
    }
}
