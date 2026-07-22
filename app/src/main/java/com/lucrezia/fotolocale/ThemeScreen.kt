@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.lucrezia.fotolocale

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

private val DEFAULT_CUSTOM = listOf(0xFF4A6FA5L, 0xFF7A8B7FL, 0xFFC9A227L, 0xFFF6F3EEL)

@Composable
fun ThemeScreen(vm: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = vm.prefs.palette

    var customColors by remember {
        mutableStateOf((current as? PaletteSpec.Custom)?.colors ?: DEFAULT_CUSTOM)
    }
    var pickerIndex by remember { mutableStateOf<Int?>(null) }
    var showImagePicker by remember { mutableStateOf(false) }
    var extracted by remember { mutableStateOf<List<Pair<String, List<Long>>>>(emptyList()) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Appearance") },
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
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("Palette", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilterChip(
                    selected = current is PaletteSpec.SystemDefault,
                    onClick = { vm.setPalette(PaletteSpec.SystemDefault) },
                    label = { Text("System default") }
                )
                FilterChip(
                    selected = current is PaletteSpec.Custom,
                    onClick = { vm.setPalette(PaletteSpec.Custom(customColors)) },
                    label = { Text("Custom") }
                )
            }

            HorizontalDivider()

            Text("Custom palette", style = MaterialTheme.typography.titleMedium)
            Text(
                "Tap a swatch to change it. The four colors are used as primary, secondary, tertiary and background.",
                style = MaterialTheme.typography.bodySmall
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                customColors.forEachIndexed { i, c ->
                    SwatchBox(Color(c), onClick = { pickerIndex = i })
                }
            }
            Button(onClick = { vm.setPalette(PaletteSpec.Custom(customColors)) }) {
                Text("Apply custom palette")
            }

            HorizontalDivider()

            Text("Palette from an image", style = MaterialTheme.typography.titleMedium)
            Text(
                "Colors are extracted on the device; nothing leaves the phone.",
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(onClick = { showImagePicker = true }) { Text("Choose image\u2026") }

            extracted.forEach { (name, colors) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            vm.setPalette(PaletteSpec.Custom(colors))
                            customColors = colors
                        }
                        .padding(8.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        colors.forEach { SwatchBox(Color(it), size = 32.dp, onClick = null) }
                    }
                    Text(
                        name,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        vm.setPalette(PaletteSpec.Custom(colors))
                        customColors = colors
                    }) { Text("Apply") }
                }
            }
        }
    }

    pickerIndex?.let { idx ->
        ColorPickerDialog(
            initial = Color(customColors[idx]),
            onPick = { c ->
                customColors = customColors.toMutableList().also { it[idx] = colorToLong(c) }
                pickerIndex = null
            },
            onDismiss = { pickerIndex = null }
        )
    }

    if (showImagePicker) {
        ImagePickDialog(
            items = vm.media.filter { !it.isVideo }.take(120),
            onPick = { m ->
                showImagePicker = false
                scope.launch {
                    val b = loadBitmap(context, m.uri, 512)
                    if (b != null) extracted = extractPaletteOptions(b)
                }
            },
            onDismiss = { showImagePicker = false }
        )
    }
}

@Composable
fun SwatchBox(color: Color, size: Dp = 48.dp, onClick: (() -> Unit)?) {
    Box(
        Modifier
            .size(size)
            .clip(RoundedCornerShape(10.dp))
            .background(color)
            .border(1.dp, Color.Black.copy(alpha = 0.15f), RoundedCornerShape(10.dp))
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
    )
}

@Composable
fun ColorPickerDialog(initial: Color, onPick: (Color) -> Unit, onDismiss: () -> Unit) {
    var r by remember { mutableStateOf(initial.red) }
    var g by remember { mutableStateOf(initial.green) }
    var b by remember { mutableStateOf(initial.blue) }
    val presets = listOf(
        0xFF111111L, 0xFF1F2937L, 0xFF4A6FA5L, 0xFF2E7D32L,
        0xFFC62828L, 0xFFC9A227L, 0xFF6A4FA3L, 0xFF00838FL,
        0xFFEC6B56L, 0xFF8D6E63L, 0xFFF6F3EEL, 0xFFFFFFFFL
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pick a color") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(r, g, b))
                        .border(1.dp, Color.Black.copy(alpha = 0.15f), RoundedCornerShape(10.dp))
                )
                LabeledSlider("R", r, 0f..1f) { r = it }
                LabeledSlider("G", g, 0f..1f) { g = it }
                LabeledSlider("B", b, 0f..1f) { b = it }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.forEach { p ->
                        SwatchBox(Color(p), size = 30.dp) {
                            val c = Color(p)
                            r = c.red; g = c.green; b = c.blue
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(Color(r, g, b)) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun ImagePickDialog(items: List<MediaItem>, onPick: (MediaItem) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose an image") },
        text = {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.height(400.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(items, key = { it.id }) { m ->
                    Box(
                        Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onPick(m) }
                    ) {
                        AsyncImage(
                            model = m.uri,
                            contentDescription = m.name,
                            modifier = Modifier.matchParentSize(),
                            contentScale = ContentScale.Crop
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
