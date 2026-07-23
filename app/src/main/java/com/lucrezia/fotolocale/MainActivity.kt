package com.lucrezia.fotolocale

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

sealed class Screen {
    data object Albums : Screen()
    data class Album(val albumId: String) : Screen()
    data class Viewer(val albumId: String, val mediaId: Long) : Screen()
    data class Editor(val mediaId: Long) : Screen()
    data class VideoEditor(val mediaId: Long) : Screen()
    data object Theme : Screen()
    data class Vault(val startUninstall: Boolean) : Screen()
}

class AppActions(
    val authenticate: (String, () -> Unit) -> Unit,
    val requestWrite: (List<Uri>, (Boolean) -> Unit) -> Unit,
    val requestDelete: (List<Uri>, (Boolean) -> Unit) -> Unit,
    val toast: (String) -> Unit,
    val uninstall: () -> Unit
)

class MainActivity : FragmentActivity() {

    private val vm: AppViewModel by viewModels()
    private var pendingSenderAction: ((Boolean) -> Unit)? = null
    private var pendingRoute by mutableStateOf<String?>(null)

    private val senderLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        val action = pendingSenderAction
        pendingSenderAction = null
        action?.invoke(res.resultCode == RESULT_OK)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        vm.onPermission(result.values.any { it })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingRoute = routeFrom(intent)
        val actions = AppActions(
            authenticate = ::authenticate,
            requestWrite = ::requestWrite,
            requestDelete = ::requestDelete,
            toast = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() },
            uninstall = {
                startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
            }
        )
        setContent {
            AppTheme(vm.prefs.palette) {
                AppRoot(
                    vm = vm,
                    actions = actions,
                    onRequestPermission = { permissionLauncher.launch(neededPermissions()) },
                    route = pendingRoute,
                    onRouteConsumed = { pendingRoute = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingRoute = routeFrom(intent)
    }

    /**
     * Explicit "route" extras (Specula, shortcuts) pass through unchanged.
     * ACTION_VIEW from a file manager or share sheet becomes a transient
     * external item viewed on its own, with metadata read from the provider.
     */
    private fun routeFrom(intent: Intent?): String? {
        intent ?: return null
        intent.getStringExtra("route")?.let { return it }
        if (intent.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        val cr = contentResolver
        var name = uri.lastPathSegment ?: "media"
        var size = 0L
        if (uri.scheme == "content") {
            try {
                cr.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (ni >= 0) c.getString(ni)?.let { name = it }
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (si >= 0) size = c.getLong(si)
                    }
                }
            } catch (e: Exception) {
            }
        }
        val mime = (if (uri.scheme == "content") try { cr.getType(uri) } catch (e: Exception) { null } else null)
            ?: intent.type
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                name.substringAfterLast('.', "").lowercase()
            )
            ?: "image/*"
        vm.externalItem = MediaItem(
            id = EXTERNAL_ITEM_ID,
            uri = uri,
            isVideo = mime.startsWith("video"),
            name = name,
            dateAddedSec = System.currentTimeMillis() / 1000,
            size = size,
            width = 0,
            height = 0,
            durationMs = 0L,
            bucket = "External",
            mime = mime
        )
        return "external"
    }

    override fun onResume() {
        super.onResume()
        vm.onPermission(hasMediaPermission())
    }

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun hasMediaPermission(): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= 34) {
            neededPermissions() + Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        } else {
            neededPermissions()
        }
        return perms.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun authenticate(title: String, onSuccess: () -> Unit) {
        val allowed = BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val can = BiometricManager.from(this).canAuthenticate(allowed)
        if (can != BiometricManager.BIOMETRIC_SUCCESS) {
            Toast.makeText(
                this,
                "No screen lock or fingerprint set up on this phone; album locks are inactive.",
                Toast.LENGTH_LONG
            ).show()
            onSuccess()
            return
        }
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(allowed)
            .build()
        prompt.authenticate(info)
    }

    /**
     * Only uris that MediaStore actually owns may go into its grant requests.
     * Vault files are app-private, and a file handed over by another app comes
     * from that app's provider; both throw if passed in. For those the answer
     * is "no system grant is needed here", and the caller writes directly with
     * whatever access it already has.
     */
    private fun mediaStoreOwned(uris: List<Uri>): List<Uri> =
        uris.filter { it.scheme == "content" && it.authority == MediaStore.AUTHORITY }

    private fun requestWrite(uris: List<Uri>, onResult: (Boolean) -> Unit) {
        val safe = mediaStoreOwned(uris)
        if (safe.isEmpty()) {
            onResult(true)
            return
        }
        pendingSenderAction = onResult
        try {
            val pi = MediaStore.createWriteRequest(contentResolver, safe)
            senderLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
        } catch (e: Exception) {
            pendingSenderAction = null
            onResult(false)
        }
    }

    private fun requestDelete(uris: List<Uri>, onResult: (Boolean) -> Unit) {
        val safe = mediaStoreOwned(uris)
        if (safe.isEmpty()) {
            onResult(true)
            return
        }
        pendingSenderAction = onResult
        try {
            val pi = MediaStore.createDeleteRequest(contentResolver, safe)
            senderLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
        } catch (e: Exception) {
            // One of the uris no longer exists (already deleted elsewhere).
            pendingSenderAction = null
            onResult(false)
        }
    }
}

@Composable
fun AppTheme(palette: PaletteSpec, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = when (palette) {
        is PaletteSpec.Custom -> customScheme(palette.colors.map { Color(it) })
        PaletteSpec.SystemDefault -> when {
            Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context)
            Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context)
            dark -> darkColorScheme()
            else -> lightColorScheme()
        }
    }
    MaterialTheme(colorScheme = scheme, typography = rubikTypography(), content = content)
}

/**
 * The whole app for a single file handed over by another app while media
 * permission has never been granted.
 *
 * It carries its own two-deep stack rather than a bare viewer, because the
 * viewer's edit action has to lead somewhere: without this, opening a photo
 * from a file manager gave a screen where every button but "info" was either
 * missing or dead. Back from the viewer leaves the task entirely, returning
 * the user to the app they came from.
 */
@Composable
private fun ExternalOnlyRoot(
    vm: AppViewModel,
    actions: AppActions,
    item: MediaItem,
    onFinish: () -> Unit
) {
    val stack = remember { mutableStateListOf<Screen>(Screen.Viewer(EXTERNAL_ID, item.id)) }
    val pop: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.size - 1) else onFinish() }
    BackHandler { pop() }

    when (val top = stack.last()) {
        is Screen.Viewer -> ViewerScreen(
            vm = vm,
            actions = actions,
            albumId = EXTERNAL_ID,
            mediaId = top.mediaId,
            onBack = onFinish,
            onEdit = { id ->
                stack.add(if (item.isVideo) Screen.VideoEditor(id) else Screen.Editor(id))
            }
        )
        is Screen.Editor -> EditorScreen(vm = vm, actions = actions, mediaId = top.mediaId, onBack = pop)
        is Screen.VideoEditor ->
            VideoEditorScreen(vm = vm, actions = actions, mediaId = top.mediaId, onBack = pop)
        else -> LaunchedEffect(Unit) { onFinish() }
    }
}

@Composable
fun AppRoot(
    vm: AppViewModel,
    actions: AppActions,
    onRequestPermission: () -> Unit,
    route: String?,
    onRouteConsumed: () -> Unit
) {
    if (!vm.permissionGranted) {
        // A file opened from outside needs no media permission: the sender's
        // uri grant covers it. Show it instead of the permission wall.
        val ext = vm.externalItem
        if (route == "external" && ext != null) {
            val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
            LaunchedEffect(route) { onRouteConsumed() }
            ExternalOnlyRoot(vm = vm, actions = actions, item = ext) { activity?.finish() }
            return
        }
        PermissionScreen(onRequestPermission)
        return
    }
    val stack = remember { mutableStateListOf<Screen>(Screen.Albums) }
    val push: (Screen) -> Unit = { stack.add(it) }
    val pop: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.size - 1) }

    BackHandler(enabled = stack.size > 1) { pop() }

    // A media item that arrived in a locked album and needs the user's
    // decision: hide it into the vault now, or view it as-is.
    var hideAsk by remember { mutableStateOf<MediaItem?>(null) }
    var mediaRouteRetried by remember { mutableStateOf(false) }

    // Deep links: launcher shortcuts ("Safe uninstall", "Vault") and the
    // Specula bridge ("vault_item:", "vault_name:", "media_item:",
    // "lock_media:"). Opening a hidden item from outside goes through the
    // same fingerprint gate as opening its locked album in-app.
    LaunchedEffect(route, vm.media) {
        if (route == null) return@LaunchedEffect
        fun resetStack() {
            while (stack.size > 1) stack.removeAt(stack.size - 1)
        }
        when {
            route == "safe_uninstall" -> {
                resetStack()
                stack.add(Screen.Vault(startUninstall = true))
                onRouteConsumed()
            }
            route == "vault" -> {
                resetStack()
                stack.add(Screen.Vault(startUninstall = false))
                onRouteConsumed()
            }
            route.startsWith("vault_item:") || route.startsWith("vault_name:") -> {
                val item = if (route.startsWith("vault_item:")) {
                    val lid = route.removePrefix("vault_item:").toLongOrNull()
                    vm.vaultMedia.firstOrNull { it.id == lid }
                } else {
                    val name = route.removePrefix("vault_name:")
                    vm.vaultMedia.filter { it.name == name }.maxByOrNull { it.dateAddedSec }
                }
                onRouteConsumed()
                if (item == null) {
                    actions.toast("Hidden item not found")
                } else {
                    actions.authenticate("Unlock to view") {
                        resetStack()
                        stack.add(Screen.Viewer(item.bucket, item.id))
                    }
                }
            }
            route == "external" -> {
                onRouteConsumed()
                val ext = vm.externalItem
                if (ext != null) {
                    resetStack()
                    stack.add(Screen.Viewer(EXTERNAL_ID, ext.id))
                }
            }
            route.startsWith("media_item:") || route.startsWith("lock_media:") -> {
                // Wait for the media scan; the effect reruns when it lands.
                if (vm.media.isEmpty()) return@LaunchedEffect
                val id = route.substringAfter(':').toLongOrNull()
                val item = vm.media.firstOrNull { it.id == id }
                if (item == null && !mediaRouteRetried) {
                    // A recording saved seconds ago may not be in the scan
                    // yet; refresh once before giving up.
                    mediaRouteRetried = true
                    vm.rescan()
                    return@LaunchedEffect
                }
                onRouteConsumed()
                mediaRouteRetried = false
                if (item == null) {
                    actions.toast("Item not found")
                } else {
                    val albumId = "bucket:" + item.bucket.ifBlank { "Other" }
                    val locked = vm.prefs.configs[albumId]?.locked == true
                    resetStack()
                    if (locked && !item.isPrivate) {
                        // The album is hidden: ask before showing anything,
                        // instead of failing later or leaking the item.
                        hideAsk = item
                    } else {
                        stack.add(Screen.Viewer(albumId, item.id))
                    }
                }
            }
            else -> onRouteConsumed()
        }
    }

    val albums = remember(vm.media, vm.vaultMedia, vm.prefs) {
        deriveAlbums(vm.media, vm.vault.albums, vm.vaultMedia, vm.prefs)
    }

    hideAsk?.let { item ->
        val albumId = "bucket:" + item.bucket.ifBlank { "Other" }
        val ref = albums.firstOrNull { it.id == albumId }
            ?: AlbumRef(albumId, item.bucket.ifBlank { "Other" }, emptyList(), true)
        // This dialog only ever appears for a deep link from outside
        // (Specula). Once the hide lands, finish the whole task so the user
        // returns straight to where they came from instead of being left
        // somewhere inside Fotolocale.
        val hostActivity =
            androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
        AlertDialog(
            onDismissRequest = { hideAsk = null },
            title = { Text("Hide the new recording?") },
            text = {
                Text(
                    "\"${item.name}\" was saved into \"${ref.title}\", which is a " +
                        "hidden album. It can be moved into the vault now. Android " +
                        "will describe the next step as deleting an item: that is " +
                        "the second half of the move, the copy is already safe."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    hideAsk = null
                    vm.runSweep(listOf(ref to listOf(item)), actions.requestDelete) { ok ->
                        if (ok) {
                            actions.toast("Recording hidden")
                            hostActivity?.finish()
                        }
                    }
                }) { Text("Hide now") }
            },
            dismissButton = {
                TextButton(onClick = {
                    hideAsk = null
                    stack.add(Screen.Viewer(albumId, item.id))
                }) { Text("View instead") }
            }
        )
    }

    // Auto-sweep: new content inside locked albums moves into the vault. An
    // in-app explainer runs first because the system dialog that follows says
    // "delete", while the operation is really the second half of a move.
    val pendingSweep = remember(albums, vm.prefs.configs) { vm.sweepPending(albums) }
    val sweepIds = remember(pendingSweep) {
        pendingSweep.flatMap { p -> p.second.map { it.id } }.toSet()
    }
    if (sweepIds.isNotEmpty() && !vm.isSweepDeclined(sweepIds) &&
        vm.transfer == null && !vm.busy && hideAsk == null
    ) {
        val count = sweepIds.size
        AlertDialog(
            onDismissRequest = { vm.declineSweep(sweepIds) },
            title = { Text("Hide $count new items?") },
            text = {
                Text(
                    "New content arrived in locked albums. It will be moved into the vault. " +
                            "Android will describe the next step as deleting $count items: " +
                            "that wording is the system's, not ours. Nothing is deleted; the " +
                            "originals leave shared storage only after being copied into the vault."
                )
            },
            confirmButton = {
                TextButton(onClick = { vm.runSweep(pendingSweep, actions.requestDelete) }) {
                    Text("Hide now")
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.declineSweep(sweepIds) }) { Text("Not now") }
            }
        )
    }

    Box(Modifier.fillMaxSize()) {
        when (val top = stack.last()) {
            Screen.Albums -> AlbumsScreen(
                vm = vm,
                actions = actions,
                onOpenAlbum = { push(Screen.Album(it)) },
                onOpenTheme = { push(Screen.Theme) },
                onOpenVault = { push(Screen.Vault(startUninstall = false)) }
            )
            is Screen.Album -> AlbumScreen(
                vm = vm,
                actions = actions,
                albumId = top.albumId,
                onBack = pop,
                onOpenViewer = { mediaId -> push(Screen.Viewer(top.albumId, mediaId)) }
            )
            is Screen.Viewer -> ViewerScreen(
                vm = vm,
                actions = actions,
                albumId = top.albumId,
                mediaId = top.mediaId,
                onBack = pop,
                onEdit = { id ->
                    val target = vm.findItem(id)
                    push(if (target?.isVideo == true) Screen.VideoEditor(id) else Screen.Editor(id))
                }
            )
            is Screen.Editor -> EditorScreen(
                vm = vm,
                actions = actions,
                mediaId = top.mediaId,
                onBack = pop
            )
            is Screen.VideoEditor -> VideoEditorScreen(
                vm = vm,
                actions = actions,
                mediaId = top.mediaId,
                onBack = pop
            )
            Screen.Theme -> ThemeScreen(vm = vm, onBack = pop)
            is Screen.Vault -> VaultScreen(
                vm = vm,
                actions = actions,
                startUninstall = top.startUninstall,
                onOpenFullVault = { push(Screen.Album(VAULT_ID)) },
                onBack = pop
            )
        }

        vm.transfer?.let { t ->
            TransferOverlay(
                state = t,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(16.dp)
            )
        }
    }
}
