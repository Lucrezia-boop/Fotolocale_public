@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lucrezia.fotolocale

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.ceil

/**
 * The vault page: stats, gated access to the full vault, the red
 * unlock-everything button, and the safe-uninstall flow (count check, typed
 * confirmation in letters, biometrics, then the system uninstall dialog).
 */
@Composable
fun VaultScreen(
    vm: AppViewModel,
    actions: AppActions,
    startUninstall: Boolean,
    onOpenFullVault: () -> Unit,
    onBack: () -> Unit
) {
    val albums = remember(vm.media, vm.vaultMedia, vm.prefs) {
        deriveAlbums(vm.media, vm.vault.albums, vm.vaultMedia, vm.prefs)
    }
    // "Folders" = every album card on the home page except the built-ins.
    val folders = albums.filter { it.id != "all" && it.id != "videos" && it.id != VAULT_ID }
    val totalFolders = folders.size
    val lockedFolders = folders.count { vm.prefs.configs[it.id]?.locked == true }
    val hiddenItems = vm.vaultMedia.size
    val hiddenBytes = vm.vault.items.sumOf { it.size }

    var uninstallStep by remember { mutableStateOf(if (startUninstall) 1 else 0) }
    var typed by remember { mutableStateOf("") }
    val expectedWord = numberToWords(totalFolders)
    val typedOk = normalizeWordInput(typed) == expectedWord && totalFolders >= 0

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Vault") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                }
            }
        )
    }) { pad ->
        Column(
            Modifier
                .padding(pad)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Shield, null,
                            Modifier.size(28.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.size(10.dp))
                        Text("One vault, per-album access", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        "Every locked album feeds its content into this single vault, kept in " +
                                "the app's private storage where no other app can see it. Opening a " +
                                "locked album shows only that album's slice; this page is the only " +
                                "place with a full view.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "$hiddenItems hidden items \u2022 ${formatSize(hiddenBytes)} \u2022 " +
                                "$lockedFolders of $totalFolders folders locked",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }
            }

            OutlinedButton(
                onClick = {
                    actions.authenticate("Open the full vault") { onOpenFullVault() }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Lock, null, Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("Open full vault contents")
            }

            Button(
                onClick = {
                    if (lockedFolders == 0) {
                        actions.toast("No folders are locked")
                    } else {
                        actions.authenticate("Unlock all folders") {
                            vm.unlockAll { stillLocked ->
                                actions.toast(
                                    if (stillLocked == 0) "All folders unlocked and restored"
                                    else "$stillLocked folders could not be fully restored"
                                )
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.LockOpen, null, Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("Unlock all folders  ($lockedFolders/$totalFolders locked)")
            }
            Text(
                "Do this before uninstalling Fotolocale. The vault lives inside the app: " +
                        "uninstalling while folders are locked permanently deletes their hidden " +
                        "content. Unlocking restores every file to the phone gallery first.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Start
            )

            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.medium
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Safe uninstall", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Android does not let an app step in front of its own uninstall, so " +
                                "always start from here (this page is also in the long-press menu " +
                                "on the app icon). The flow checks the vault, asks for a typed " +
                                "confirmation and your fingerprint, then opens the system uninstall " +
                                "dialog.",
                        style = MaterialTheme.typography.bodySmall
                    )

                    if (uninstallStep == 0) {
                        OutlinedButton(onClick = { uninstallStep = 1 }) {
                            Text("Uninstall Fotolocale\u2026")
                        }
                    }

                    if (uninstallStep >= 1) {
                        val allClear = lockedFolders == 0
                        Text(
                            if (allClear)
                                "0/$totalFolders folders locked. The vault is empty of locked content."
                            else
                                "$lockedFolders/$totalFolders folders are still locked. Their hidden " +
                                        "content WILL BE LOST on uninstall. Use the red button above first.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (allClear) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error
                        )
                        if (uninstallStep == 1) {
                            Button(onClick = { uninstallStep = 2 }) {
                                Text("I have checked, continue")
                            }
                        }
                    }

                    if (uninstallStep >= 2) {
                        Text(
                            "Type, in letters and without capitals, the total number of folders " +
                                    "shown on the red button ($lockedFolders/$totalFolders).",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = typed,
                            onValueChange = { typed = it.lowercase(Locale.ROOT) },
                            label = { Text("For example, for 19 type nineteen") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                actions.authenticate("Confirm uninstall") {
                                    actions.uninstall()
                                }
                            },
                            enabled = typedOk,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            )
                        ) {
                            Text(if (typedOk) "Confirm with fingerprint and uninstall" else "Type the number to enable")
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

/** One moving bar with the three live figures: MB/totMB, percent, objects/total. */
@Composable
fun TransferOverlay(state: TransferState, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(state.label, style = MaterialTheme.typography.titleSmall)
            LinearProgressIndicator(
                progress = { state.fraction },
                modifier = Modifier.fillMaxWidth()
            )
            // Whole MB, rounded up, and width-anchored figures: each moving
            // number sits right-aligned in an invisible box sized by its own
            // maximum ("total MB", "100%", total files), so nothing to its
            // right ever shifts and the percent stays put in the middle.
            val pct = (state.fraction * 100).toInt()
            val doneMb = ceil(state.bytesDone / 1048576.0).toLong()
            val totMb = ceil(state.bytesTotal / 1048576.0).toLong()
            val small = MaterialTheme.typography.bodySmall

            @Composable
            fun AnchoredNumber(value: String, widest: String) {
                Box(contentAlignment = Alignment.CenterEnd) {
                    Text(widest, style = small, modifier = Modifier.alpha(0f))
                    Text(value, style = small)
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (state.bytesTotal > 0) {
                    Row {
                        AnchoredNumber("$doneMb", "$totMb")
                        Text(" / $totMb MB", style = small)
                    }
                } else {
                    Text("\u2014", style = small)
                }
                Row {
                    AnchoredNumber("$pct", "100")
                    Text("%", style = small)
                }
                Row {
                    AnchoredNumber("${state.itemsDone}", "${state.itemsTotal}")
                    Text("/${state.itemsTotal} files", style = small)
                }
            }
        }
    }
}
