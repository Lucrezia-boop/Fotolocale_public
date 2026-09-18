@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class
)

package com.lucrezia.fotolocale

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

// ---------------------------------------------------------------- permission

@Composable
fun PermissionScreen(onRequest: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.padding(32.dp)
        ) {
            Icon(
                Icons.Default.PhotoLibrary, null,
                Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Text("Fotolocale", style = MaterialTheme.typography.headlineSmall)
            Text(
                "The app needs access to the photos and videos on this phone. " +
                        "Everything stays on the device: the app has no internet permission.",
                style = MaterialTheme.typography.bodyMedium
            )
            Button(onClick = onRequest) { Text("Allow access") }
        }
    }
}

// ---------------------------------------------------------------- albums list

@Composable
fun AlbumsScreen(
    vm: AppViewModel,
    actions: AppActions,
    onOpenAlbum: (String) -> Unit,
    onOpenTheme: () -> Unit,
    onOpenVault: () -> Unit
) {
    val globalFilter = vm.filterFor(GLOBAL_ID)
    val albums = remember(vm.media, vm.vaultMedia, vm.prefs) {
        deriveAlbums(vm.media, vm.vault.albums, vm.vaultMedia, vm.prefs)
    }
    val visible = remember(albums, globalFilter) {
        val home = albums.filter { it.id != VAULT_ID }
        if (globalFilter.isEmpty()) home
        else home
            .map { a -> a.copy(items = a.items.filter { matchesTypeFilter(it, globalFilter) }) }
            .filter { it.items.isNotEmpty() || it.isUser }
    }
    var showSort by remember { mutableStateOf(false) }
    var showFilter by remember { mutableStateOf(false) }
    var showNewAlbum by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Fotolocale") },
                actions = {
                    IconButton(onClick = onOpenVault) {
                        Icon(
                            Icons.Default.Shield, "Vault",
                            tint = if (vm.vaultMedia.isNotEmpty()) MaterialTheme.colorScheme.primary
                            else LocalContentColor.current
                        )
                    }
                    IconButton(onClick = { showFilter = true }) {
                        Icon(
                            Icons.Default.FilterAlt, "Filter by type",
                            tint = if (globalFilter.isNotEmpty()) MaterialTheme.colorScheme.primary
                            else LocalContentColor.current
                        )
                    }
                    IconButton(onClick = { showSort = true }) {
                        Icon(Icons.AutoMirrored.Filled.Sort, "Global sorting")
                    }
                    IconButton(onClick = onOpenTheme) {
                        Icon(Icons.Default.Palette, "Appearance")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showNewAlbum = true }) {
                Icon(Icons.Default.Add, "New album")
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            // Classification never depends on the active type filter: an album
            // that is empty under the filter is still a valid move destination.
            val writableIds = remember(albums) {
                albums.filter { isWritableAlbum(it) }.map { it.id }.toSet()
            }
            val nowrite = visible.filter { it.id !in writableIds }
            val personal = visible.filter { it.id in writableIds }
            val nowriteOpen = !vm.isSectionCollapsed("nowrite")
            val personalOpen = !vm.isSectionCollapsed("personal")

            LazyVerticalGrid(
                columns = GridCells.Adaptive(150.dp),
                state = vm.gridStateFor("__home__"),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "hdr-nowrite", span = { GridItemSpan(maxLineSpan) }) {
                    SectionBanner("nowrite", nowriteOpen) { vm.toggleSection("nowrite") }
                }
                if (nowriteOpen) {
                    items(nowrite, key = { it.id }) { album ->
                        val cfg = vm.prefs.configs[album.id] ?: AlbumConfig()
                        AlbumCard(album, cfg) {
                            if (cfg.locked) {
                                actions.authenticate("Unlock \u201C${album.title}\u201D") { onOpenAlbum(album.id) }
                            } else {
                                onOpenAlbum(album.id)
                            }
                        }
                    }
                }
                item(key = "hdr-personal", span = { GridItemSpan(maxLineSpan) }) {
                    SectionBanner("personal", personalOpen) { vm.toggleSection("personal") }
                }
                if (personalOpen) {
                    items(personal, key = { it.id }) { album ->
                        val cfg = vm.prefs.configs[album.id] ?: AlbumConfig()
                        AlbumCard(album, cfg) {
                            if (cfg.locked) {
                                actions.authenticate("Unlock \u201C${album.title}\u201D") { onOpenAlbum(album.id) }
                            } else {
                                onOpenAlbum(album.id)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSort) {
        SortSheet(
            rules = vm.prefs.sorts[GLOBAL_ID] ?: defaultRules(),
            resetLabel = "Reset to date, newest first",
            onReset = { vm.setSort(GLOBAL_ID, defaultRules()) },
            onRules = { vm.setSort(GLOBAL_ID, it) },
            onDismiss = { showSort = false }
        )
    }
    if (showFilter) {
        FilterSheet(
            filter = globalFilter,
            clearLabel = "Show everything",
            onFilter = { vm.setFilter(GLOBAL_ID, it) },
            onDismiss = { showFilter = false }
        )
    }
    if (showNewAlbum) {
        NewAlbumDialog(
            onCreate = { name ->
                vm.createAlbum(name)
                actions.toast("Album created")
                showNewAlbum = false
            },
            onDismiss = { showNewAlbum = false }
        )
    }
}

@Composable
fun SectionBanner(title: String, expanded: Boolean, onToggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 6.dp, vertical = 8.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f)
        )
        Icon(
            Icons.Default.KeyboardArrowDown,
            contentDescription = if (expanded) "Collapse" else "Expand",
            modifier = Modifier.rotate(if (expanded) 180f else 0f)
        )
    }
}

@Composable
fun AlbumCard(album: AlbumRef, cfg: AlbumConfig, onClick: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1.2f)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            val cover = album.items.maxByOrNull { it.dateAddedSec }
            // A locked album never shows its content on the cover.
            if (!cfg.hideThumb && !cfg.locked && cover != null) {
                AsyncImage(
                    model = cover.uri,
                    contentDescription = album.title,
                    modifier = Modifier.matchParentSize(),
                    contentScale = ContentScale.Crop
                )
            } else {
                Icon(
                    Icons.Default.Image, null,
                    Modifier.align(Alignment.Center).size(40.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (cfg.locked) {
                Icon(
                    Icons.Default.Lock, "Locked",
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                        .padding(5.dp)
                        .size(16.dp),
                    tint = Color.White
                )
            }
        }
        Text(
            album.title,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp)
        )
        Text(
            "${album.items.size} items",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
        )
    }
}

// ---------------------------------------------------------------- album grid

@Composable
fun AlbumScreen(
    vm: AppViewModel,
    actions: AppActions,
    albumId: String,
    onBack: () -> Unit,
    onOpenViewer: (Long) -> Unit
) {
    val albums = remember(vm.media, vm.vaultMedia, vm.prefs) {
        deriveAlbums(vm.media, vm.vault.albums, vm.vaultMedia, vm.prefs)
    }
    val album = albums.firstOrNull { it.id == albumId }
    if (album == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val isSystemAlbum = albumId == "all" || albumId == "videos" || albumId == VAULT_ID
    val rules = vm.sortRulesFor(albumId)
    val typeFilter = vm.filterFor(albumId)
    val filtered = remember(album.items, typeFilter) {
        album.items.filter { matchesTypeFilter(it, typeFilter) }
    }
    val sorted = remember(filtered, rules) { filtered.sortedWith(comparatorFor(rules)) }
    val sections = remember(sorted, rules) { buildSections(sorted, rules.firstOrNull()) }

    val gridState = vm.gridStateFor(albumId)

    // The flat order the grid actually emits: one header per section, then its
    // items. Finding a media id here gives its true scroll index, headers and
    // all, without tracking spans by hand. Rebuilt only when the sections do.
    val layoutIndexOf = remember(sections) {
        val index = HashMap<Long, Int>()
        var pos = 0
        sections.forEach { sec ->
            pos++ // the section header occupies one slot
            sec.items.forEach { m ->
                index[m.id] = pos
                pos++
            }
        }
        index
    }

    // When the viewer closes it names the item it ended on. Reveal it once, so
    // paging through photos and pressing back lands on the right one. If it is
    // already on screen the position is left untouched, so an ordinary open and
    // close keeps the exact pixel offset the remembered state carries.
    LaunchedEffect(sections) {
        val target = vm.consumeGridReveal() ?: return@LaunchedEffect
        val idx = layoutIndexOf[target] ?: return@LaunchedEffect
        // Let the grid restore its remembered position first. Reading layout on
        // the same frame the effect launches can see an empty list, which would
        // trigger a needless scroll and lose the exact offset on a plain open
        // and close. One settled frame makes the visibility check trustworthy.
        withFrameNanos { }
        // Only scroll when the item is not already showing. An ordinary open
        // and close leaves it visible, so its exact offset is kept; a scroll
        // only happens when the user paged to something now off screen.
        val visible = gridState.layoutInfo.visibleItemsInfo
        val alreadyVisible = visible.any { it.index == idx }
        if (!alreadyVisible) gridState.scrollToItem(idx)
    }

    var selected by remember(albumId) { mutableStateOf(setOf<Long>()) }
    val selecting = selected.isNotEmpty()
    var showSort by remember { mutableStateOf(false) }
    var showFilter by remember { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var showNewAlbum by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }
    var showDeleteAlbum by remember { mutableStateOf(false) }
    var confirmDeleteSelection by remember { mutableStateOf(false) }
    var lockExplainFor by remember { mutableStateOf<List<MediaItem>?>(null) }
    val cfg = vm.prefs.configs[albumId] ?: AlbumConfig()

    val publicUnhidden = album.items.filterNot { it.isPrivate }

    /**
     * Moves the selection into [targetId]. Hidden items leaving the vault for
     * an unlocked album need a fresh fingerprint/PIN first, since that makes
     * them visible to every app again; the source album stays locked.
     */
    fun moveSelection(targetId: String, targetTitle: String, relPath: String, label: String) {
        val sel = sorted.filter { it.id in selected }
        val targetLocked = vm.prefs.configs[targetId]?.locked == true
        val go = {
            vm.moveItems(sel, targetId, targetTitle, relPath, actions.requestWrite) { moved, failed, cancelled ->
                actions.toast(
                    when {
                        cancelled && moved > 0 -> "Moved $moved items; the rest was cancelled"
                        cancelled -> "Move cancelled"
                        failed > 0 -> "Moved $moved items; $failed could not go into that folder"
                        else -> "Moved $moved items into $label"
                    }
                )
                selected = emptySet()
            }
        }
        if (sel.any { it.isPrivate } && !targetLocked) {
            actions.authenticate("Move out of the vault") { go() }
        } else {
            go()
        }
    }

    fun deleteItems(items: List<MediaItem>, after: () -> Unit) {
        val priv = items.filter { it.isPrivate }.map { it.id }
        val pub = items.filterNot { it.isPrivate }.map { it.uri }
        fun deletePub() {
            if (pub.isEmpty()) {
                after()
            } else {
                actions.requestDelete(pub) { ok ->
                    if (ok) vm.rescan()
                    after()
                }
            }
        }
        if (priv.isNotEmpty()) vm.deleteVaultItems(priv) { deletePub() } else deletePub()
    }

    Scaffold(topBar = {
        if (selecting) {
            TopAppBar(
                title = { Text("${selected.size} selected") },
                navigationIcon = {
                    IconButton(onClick = { selected = emptySet() }) {
                        Icon(Icons.Default.Close, "Cancel selection")
                    }
                },
                actions = {
                    IconButton(onClick = { selected = sorted.map { it.id }.toSet() }) {
                        Icon(Icons.Default.SelectAll, "Select all")
                    }
                    IconButton(onClick = {
                        val sel = sorted.filter { it.id in selected }
                        if (sel.any { it.isPrivate }) {
                            confirmDeleteSelection = true
                        } else {
                            deleteItems(sel) { selected = emptySet() }
                        }
                    }) {
                        Icon(Icons.Default.Delete, "Delete selection")
                    }
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                    val selHasHidden = sorted.any { it.id in selected && it.isPrivate }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = {
                                Text(if (selHasHidden) "Move out to album\u2026" else "Move to album\u2026")
                            },
                            onClick = { menu = false; showAdd = true }
                        )
                        DropdownMenuItem(
                            text = { Text("New album from selection\u2026") },
                            onClick = { menu = false; showNewAlbum = true }
                        )
                    }
                }
            )
        } else {
            TopAppBar(
                title = { Text(album.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showFilter = true }) {
                        Icon(
                            Icons.Default.FilterAlt, "Filter by type",
                            tint = if (typeFilter.isNotEmpty()) MaterialTheme.colorScheme.primary
                            else LocalContentColor.current
                        )
                    }
                    IconButton(onClick = { showSort = true }) {
                        Icon(Icons.AutoMirrored.Filled.Sort, "Sorting")
                    }
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Select all") },
                            onClick = { menu = false; selected = sorted.map { it.id }.toSet() }
                        )
                        DropdownMenuItem(
                            text = { Text("Album options") },
                            onClick = { menu = false; showOptions = true }
                        )
                        DropdownMenuItem(
                            text = { Text("Rename album\u2026") },
                            onClick = { menu = false; showRename = true }
                        )
                        if (!isSystemAlbum) {
                            DropdownMenuItem(
                                text = { Text("Delete album\u2026") },
                                onClick = { menu = false; showDeleteAlbum = true }
                            )
                        }
                    }
                }
            )
        }
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())

            // Items that arrived after locking and were not yet swept into the
            // vault (e.g. the system confirmation was dismissed).
            if (cfg.locked && publicUnhidden.isNotEmpty()) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            "${publicUnhidden.size} items are not hidden yet",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { lockExplainFor = publicUnhidden }) { Text("Hide now") }
                    }
                }
            }

            if (sorted.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Nothing here yet", style = MaterialTheme.typography.bodyLarge)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(104.dp),
                    state = gridState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    sections.forEach { sec ->
                        item(key = "header-${sec.title}", span = { GridItemSpan(maxLineSpan) }) {
                            SectionHeader(
                                section = sec,
                                allSelected = sec.items.isNotEmpty() && sec.items.all { it.id in selected },
                                onToggle = { checked ->
                                    val ids = sec.items.map { it.id }
                                    selected = if (checked) selected + ids else selected - ids.toSet()
                                }
                            )
                        }
                        items(sec.items, key = { it.id }) { m ->
                            ThumbCell(
                                m = m,
                                selecting = selecting,
                                isSelected = m.id in selected,
                                onClick = {
                                    if (selecting) {
                                        selected =
                                            if (m.id in selected) selected - m.id else selected + m.id
                                    } else {
                                        onOpenViewer(m.id)
                                    }
                                },
                                onLong = { selected = selected + m.id }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSort) {
        SortSheet(
            rules = rules,
            resetLabel = "Follow global sorting",
            onReset = { vm.clearSort(albumId) },
            onRules = { vm.setSort(albumId, it) },
            onDismiss = { showSort = false }
        )
    }
    if (showFilter) {
        FilterSheet(
            filter = typeFilter,
            clearLabel = "Follow global filter",
            onFilter = { vm.setFilter(albumId, it) },
            onDismiss = { showFilter = false }
        )
    }
    if (showOptions) {
        AlbumOptionsDialog(
            cfg = cfg,
            lockAllowed = !isSystemAlbum,
            onDismiss = { showOptions = false },
            onHideThumb = { vm.setConfig(albumId, cfg.copy(hideThumb = it)) },
            onLockChange = { locked ->
                if (locked) {
                    if (publicUnhidden.isEmpty()) {
                        actions.authenticate("Lock this album") {
                            vm.lockAlbum(albumId, album.title, emptyList(), actions.requestDelete) { ok ->
                                if (ok) actions.toast("Album locked")
                            }
                        }
                    } else {
                        lockExplainFor = publicUnhidden
                    }
                } else {
                    actions.authenticate("Remove album lock") {
                        vm.unlockAlbum(albumId) {
                            actions.toast("Items restored to the phone gallery")
                        }
                    }
                }
            }
        )
    }
    if (showRename) {
        RenameAlbumDialog(
            initial = album.title,
            onRename = { name ->
                vm.setRename(albumId, name)
                showRename = false
            },
            onDismiss = { showRename = false }
        )
    }
    if (showDeleteAlbum) {
        val privCount = album.items.count { it.isPrivate }
        val pubCount = album.items.size - privCount
        DeleteAlbumDialog(
            albumTitle = album.title,
            isUser = album.isUser,
            privCount = privCount,
            pubCount = pubCount,
            onConfirm = {
                showDeleteAlbum = false
                if (album.items.isEmpty()) {
                    // Empty (planned) album: only the card goes away.
                    vm.removeAlbumMeta(albumId)
                    onBack()
                } else {
                    val finish = {
                        vm.removeAlbumMeta(albumId)
                        onBack()
                    }
                    val deletePublic = {
                        if (pubCount > 0) {
                            actions.requestDelete(
                                album.items.filterNot { it.isPrivate }.map { it.uri }
                            ) { ok ->
                                if (ok) vm.rescan()
                                finish()
                            }
                        } else finish()
                    }
                    if (privCount > 0) {
                        vm.deleteVaultAlbum(albumId) { deletePublic() }
                    } else deletePublic()
                }
            },
            onDismiss = { showDeleteAlbum = false }
        )
    }
    if (confirmDeleteSelection) {
        val sel = sorted.filter { it.id in selected }
        AlertDialog(
            onDismissRequest = { confirmDeleteSelection = false },
            title = { Text("Delete ${sel.size} items?") },
            text = { Text("The selection includes hidden items. Hidden items are deleted permanently and cannot be recovered from any trash.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteSelection = false
                    deleteItems(sel) { selected = emptySet() }
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteSelection = false }) { Text("Cancel") }
            }
        )
    }
    if (showAdd) {
        val hasHidden = sorted.any { it.id in selected && it.isPrivate }
        MoveToAlbumDialog(
            targets = albums.filter { it.id != albumId && isWritableAlbum(it) },
            lockedIds = vm.prefs.configs.filterValues { it.locked }.keys,
            movingOut = hasHidden,
            onPick = { target ->
                showAdd = false
                moveSelection(target.id, target.title, targetRelPath(target), "\u201C${target.title}\u201D")
            },
            onDismiss = { showAdd = false }
        )
    }
    if (showNewAlbum) {
        NewAlbumDialog(
            onCreate = { name ->
                showNewAlbum = false
                val clean = name.trim()
                vm.createAlbum(clean)
                moveSelection("bucket:$clean", clean, defaultRelPath(clean), "\u201C$clean\u201D")
            },
            onDismiss = { showNewAlbum = false }
        )
    }
    lockExplainFor?.let { pubItems ->
        AlertDialog(
            onDismissRequest = { lockExplainFor = null },
            title = { Text("Move ${pubItems.size} items into the vault?") },
            text = {
                Text(
                    "Locking hides this album from every other app by moving its files " +
                            "into the vault. Android will describe the next step as deleting " +
                            "${pubItems.size} items: that wording is the system's. Nothing is " +
                            "deleted; the originals leave shared storage only after being " +
                            "copied into the vault."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    lockExplainFor = null
                    actions.authenticate("Lock this album") {
                        vm.lockAlbum(albumId, album.title, pubItems, actions.requestDelete) { ok ->
                            actions.toast(
                                if (ok) "Album hidden from every other app" else "Lock cancelled"
                            )
                        }
                    }
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = { lockExplainFor = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
fun SectionHeader(section: Section, allSelected: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp)
    ) {
        Text(
            section.title,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f)
        )
        Text(
            "${section.items.size}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
        )
        Checkbox(checked = allSelected, onCheckedChange = onToggle)
    }
}

@Composable
fun ThumbCell(
    m: MediaItem,
    selecting: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLong: () -> Unit
) {
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLong)
    ) {
        AsyncImage(
            model = m.uri,
            contentDescription = m.name,
            modifier = Modifier.matchParentSize(),
            contentScale = ContentScale.Crop
        )
        if (m.isVideo) {
            Icon(
                Icons.Default.PlayCircle, null,
                Modifier.align(Alignment.Center).size(28.dp),
                tint = Color.White.copy(alpha = 0.9f)
            )
            Text(
                formatDuration(m.durationMs),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp)
            )
        }
        if (isSelected) {
            Box(
                Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.30f))
            )
        }
        if (selecting) {
            Icon(
                if (isSelected) Icons.Default.CheckCircle else Icons.Outlined.Circle,
                contentDescription = null,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp).size(20.dp),
                tint = if (isSelected) MaterialTheme.colorScheme.primary else Color.White
            )
        }
    }
}

// ---------------------------------------------------------------- sort sheet

private fun setRule(rules: List<SortRule>, key: SortKey, ascending: Boolean): List<SortRule> {
    val idx = rules.indexOfFirst { it.key == key }
    return if (idx >= 0) {
        rules.toMutableList().also { it[idx] = SortRule(key, ascending) }
    } else {
        rules + SortRule(key, ascending)
    }
}

@Composable
fun SortSheet(
    rules: List<SortRule>,
    resetLabel: String,
    onReset: () -> Unit,
    onRules: (List<SortRule>) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Sorting", style = MaterialTheme.typography.titleLarge)
            Text(
                "Enable one or more keys. They apply together, in the order you enable them (the number shows the priority).",
                style = MaterialTheme.typography.bodySmall
            )
            SortKey.entries.forEach { key ->
                val idx = rules.indexOfFirst { it.key == key }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (idx >= 0) "${idx + 1}" else " ",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        sortLabel(key),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = idx < 0,
                        onClick = { onRules(rules.filterNot { it.key == key }) },
                        label = { Text("Off") }
                    )
                    FilterChip(
                        selected = idx >= 0 && rules[idx].ascending,
                        onClick = { onRules(setRule(rules, key, true)) },
                        label = { Text("Asc") }
                    )
                    FilterChip(
                        selected = idx >= 0 && !rules[idx].ascending,
                        onClick = { onRules(setRule(rules, key, false)) },
                        label = { Text("Desc") }
                    )
                }
            }
            TextButton(onClick = onReset) { Text(resetLabel) }
        }
    }
}

// ---------------------------------------------------------------- filter sheet

@Composable
fun FilterSheet(
    filter: Set<String>,
    clearLabel: String,
    onFilter: (Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Filter by type", style = MaterialTheme.typography.titleLarge)
            Text(
                "Show only the selected types. Nothing selected shows everything.",
                style = MaterialTheme.typography.bodySmall
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("photo", "gif", "video").forEach { key ->
                    FilterChip(
                        selected = key in filter,
                        onClick = {
                            onFilter(if (key in filter) filter - key else filter + key)
                        },
                        label = { Text(filterLabel(key)) }
                    )
                }
            }
            TextButton(onClick = { onFilter(emptySet()) }) { Text(clearLabel) }
        }
    }
}

// ---------------------------------------------------------------- dialogs

@Composable
fun AlbumOptionsDialog(
    cfg: AlbumConfig,
    lockAllowed: Boolean,
    onDismiss: () -> Unit,
    onHideThumb: (Boolean) -> Unit,
    onLockChange: (Boolean) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Album options") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Hide cover thumbnail", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Show a neutral icon instead of the latest photo",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(checked = cfg.hideThumb, onCheckedChange = onHideThumb)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Lock and hide", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (lockAllowed)
                                "Contents move into the app's private vault, invisible to every other app. Fingerprint or device PIN required to open. New items in this album are swept into the vault automatically."
                            else
                                "This album cannot be locked; lock its source folders instead.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = cfg.locked,
                        onCheckedChange = onLockChange,
                        enabled = lockAllowed
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } }
    )
}

@Composable
fun RenameAlbumDialog(initial: String, onRename: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename album") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Album name") },
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank()) onRename(name.trim()) },
                enabled = name.isNotBlank()
            ) { Text("Rename") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun DeleteAlbumDialog(
    albumTitle: String,
    isUser: Boolean,
    privCount: Int,
    pubCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val message = when {
        privCount + pubCount == 0 ->
            "Remove the empty album \u201C$albumTitle\u201D?"
        privCount > 0 && pubCount > 0 ->
            "Delete \u201C$albumTitle\u201D and all its files? $privCount hidden items are deleted permanently right away; the $pubCount visible items are deleted after the system confirmation."
        privCount > 0 ->
            "Delete \u201C$albumTitle\u201D and its $privCount hidden items? Hidden items are deleted permanently and cannot be recovered from any trash."
        else ->
            "Delete \u201C$albumTitle\u201D and its $pubCount items from the phone?"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete album") },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun MoveToAlbumDialog(
    targets: List<AlbumRef>,
    onPick: (AlbumRef) -> Unit,
    onDismiss: () -> Unit,
    lockedIds: Set<String> = emptySet(),
    movingOut: Boolean = false
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (movingOut) "Move out to album" else "Move to album") },
        text = {
            if (targets.isEmpty()) {
                Text("No other albums yet. Use \u201CNew album from selection\u201D instead.")
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    Text(
                        if (movingOut)
                            "Hidden items leave the vault into the chosen album and show in the " +
                                    "phone gallery again. This album stays locked with the rest of " +
                                    "its items. A locked destination keeps them hidden."
                        else
                            "Items physically move into the chosen folder and leave this one. " +
                                    "Albums in the \u201Cnowrite\u201D home section cannot receive moves.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    targets.forEach { a ->
                        Text(
                            "${a.title}  (${a.items.size})" +
                                    if (a.id in lockedIds) "  \u00B7 locked" else "",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onPick(a) }
                                .padding(12.dp)
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun NewAlbumDialog(onCreate: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New album") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Album name") },
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank()) onCreate(name.trim()) },
                enabled = name.isNotBlank()
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
