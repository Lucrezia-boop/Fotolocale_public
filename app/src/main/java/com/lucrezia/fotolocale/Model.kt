package com.lucrezia.fotolocale

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

val SECTION_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy")

/** Prefs key that applies to all albums unless an album overrides it. */
const val GLOBAL_ID = "__global__"

/** Synthetic album holding every hidden item across all locked albums. */
const val VAULT_ID = "__vault__"
const val EXTERNAL_ID = "__external__"
const val EXTERNAL_ITEM_ID = Long.MIN_VALUE + 7

enum class SortKey { DATE, SIZE, DURATION, RESOLUTION }

data class SortRule(val key: SortKey, val ascending: Boolean)

fun defaultRules(): List<SortRule> = listOf(SortRule(SortKey.DATE, false))

data class MediaItem(
    val id: Long,
    val uri: Uri,
    val isVideo: Boolean,
    val name: String,
    val dateAddedSec: Long,
    val size: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val bucket: String,
    val mime: String,
    val relPath: String = "",
    val isPrivate: Boolean = false
) {
    val pixels: Long get() = width.toLong() * height.toLong()
    val isGif: Boolean get() = mime.equals("image/gif", ignoreCase = true)
}

data class AlbumConfig(val hideThumb: Boolean = false, val locked: Boolean = false)

data class UserAlbum(val id: String, val name: String, val ids: List<Long>)

sealed class PaletteSpec {
    data object SystemDefault : PaletteSpec()
    data class Custom(val colors: List<Long>) : PaletteSpec() // 4 ARGB colors
}

data class AppPrefs(
    val userAlbums: List<UserAlbum> = emptyList(), // legacy virtual albums, migrated on first run
    val planned: List<String> = emptyList(),       // folder-backed albums created in-app
    val collapsed: List<String> = emptyList(),     // collapsed home sections ("nowrite", "personal")
    val configs: Map<String, AlbumConfig> = emptyMap(),
    val sorts: Map<String, List<SortRule>> = emptyMap(),
    val filters: Map<String, List<String>> = emptyMap(), // "photo" | "gif" | "video"
    val renames: Map<String, String> = emptyMap(),
    val palette: PaletteSpec = PaletteSpec.SystemDefault
)

data class AlbumRef(val id: String, val title: String, val items: List<MediaItem>, val isUser: Boolean)

// ---------------------------------------------------------------- type filter

fun matchesTypeFilter(m: MediaItem, filter: Set<String>): Boolean {
    if (filter.isEmpty()) return true
    return ("video" in filter && m.isVideo) ||
            ("gif" in filter && m.isGif) ||
            ("photo" in filter && !m.isVideo && !m.isGif)
}

fun filterLabel(key: String): String = when (key) {
    "photo" -> "Photos"
    "gif" -> "GIFs"
    else -> "Videos"
}

// ---------------------------------------------------------------- albums

/**
 * Builds the album list from the MediaStore scan (public items), the vault
 * (hidden items of locked albums), and prefs (user albums and renames).
 * Hidden items never appear in "All media" or "Videos"; they only exist
 * inside their own auth-gated album.
 */
fun deriveAlbums(
    media: List<MediaItem>,
    vaultAlbums: List<VaultAlbum>,
    vaultMedia: List<MediaItem>,
    prefs: AppPrefs
): List<AlbumRef> {
    val all = AlbumRef("all", "All media", media, false)
    val videos = AlbumRef("videos", "Videos", media.filter { it.isVideo }, false)
    val plannedSet = prefs.planned.toSet()
    val buckets = media
        .groupBy { it.bucket.ifBlank { "Other" } }
        .map { (b, items) -> AlbumRef("bucket:$b", b, items, b in plannedSet) }
    val existingTitles = buckets.map { it.title }.toSet()
    val planned = prefs.planned
        .filter { it !in existingTitles }
        .map { name -> AlbumRef("bucket:$name", name, emptyList(), true) }
    val folderAlbums = (buckets + planned).sortedBy { it.title.lowercase() }

    val base = listOf(all, videos) + folderAlbums
    val vaultByAlbum = vaultMedia.groupBy { it.bucket }
    val merged = base.map { a ->
        val hidden = vaultByAlbum[a.id]
        if (hidden != null) a.copy(items = a.items + hidden) else a
    }
    val baseIds = base.map { it.id }.toSet()
    val orphans = vaultAlbums
        .filter { it.id !in baseIds }
        .map { va -> AlbumRef(va.id, va.title, vaultByAlbum[va.id] ?: emptyList(), false) }

    val vaultAll = AlbumRef(VAULT_ID, "Vault", vaultMedia, false)

    return (merged + orphans).map { a ->
        val rename = prefs.renames[a.id]
        if (rename != null) a.copy(title = rename) else a
    } + vaultAll
}

/** Folder path a move into this album should target. */
fun targetRelPath(album: AlbumRef): String {
    val counts = album.items
        .filterNot { it.isPrivate }
        .mapNotNull { it.relPath.ifBlank { null } }
        .groupingBy { it }
        .eachCount()
    return counts.maxByOrNull { it.value }?.key ?: defaultRelPath(album.title)
}

/**
 * Android only lets MediaStore rewrite an item's folder when the destination
 * sits under Pictures/ or DCIM/. Everything else (WhatsApp trees, Download,
 * app-owned folders) and the synthetic albums cannot receive moves.
 */
fun isWritableAlbum(a: AlbumRef): Boolean {
    if (a.id == "all" || a.id == "videos" || a.id == VAULT_ID) return false
    val rel = targetRelPath(a)
    return rel.startsWith("Pictures/") || rel.startsWith("DCIM/")
}

fun defaultRelPath(name: String): String =
    "Pictures/" + name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "Album" } + "/"

/** 0..999 in lowercase letters with no separators, e.g. 19 -> "nineteen". */
fun numberToWords(n: Int): String {
    val units = listOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen"
    )
    val tens = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    return when {
        n < 0 -> ""
        n < 20 -> units[n]
        n < 100 -> tens[n / 10] + (if (n % 10 > 0) units[n % 10] else "")
        n < 1000 -> units[n / 100] + "hundred" + (if (n % 100 > 0) numberToWords(n % 100) else "")
        else -> n.toString()
    }
}

fun normalizeWordInput(s: String): String = s.lowercase().replace(Regex("[^a-z]"), "")

// ---------------------------------------------------------------- sorting

fun comparatorFor(rules: List<SortRule>): Comparator<MediaItem> {
    var cmp: Comparator<MediaItem>? = null
    rules.forEach { rule ->
        val base: Comparator<MediaItem> = when (rule.key) {
            SortKey.DATE -> compareBy { it.dateAddedSec }
            SortKey.SIZE -> compareBy { it.size }
            SortKey.DURATION -> compareBy { it.durationMs }
            SortKey.RESOLUTION -> compareBy { it.pixels }
        }
        val directed = if (rule.ascending) base else base.reversed()
        cmp = cmp?.then(directed) ?: directed
    }
    return cmp ?: compareByDescending { it.dateAddedSec }
}

fun sortLabel(key: SortKey): String = when (key) {
    SortKey.DATE -> "Date added"
    SortKey.SIZE -> "File size"
    SortKey.DURATION -> "Duration"
    SortKey.RESOLUTION -> "Resolution (pixels)"
}

// ---------------------------------------------------------------- sections

data class Section(val title: String, val items: List<MediaItem>)

fun buildSections(items: List<MediaItem>, primary: SortRule?): List<Section> {
    val keyFn: (MediaItem) -> String = when (primary?.key) {
        null, SortKey.DATE -> { m ->
            Instant.ofEpochSecond(m.dateAddedSec).atZone(ZoneId.systemDefault())
                .toLocalDate().format(SECTION_DATE)
        }
        SortKey.SIZE -> { m -> sizeBucketLabel(m.size) }
        SortKey.DURATION -> { m -> durationBucketLabel(m) }
        SortKey.RESOLUTION -> { m -> resolutionBucketLabel(m.pixels) }
    }
    val map = LinkedHashMap<String, MutableList<MediaItem>>()
    items.forEach { map.getOrPut(keyFn(it)) { mutableListOf() }.add(it) }
    return map.map { Section(it.key, it.value) }
}

fun sizeBucketLabel(bytes: Long): String = when {
    bytes < 1_048_576L -> "Under 1 MB"
    bytes < 10_485_760L -> "1\u201310 MB"
    bytes < 104_857_600L -> "10\u2013100 MB"
    else -> "Over 100 MB"
}

fun durationBucketLabel(m: MediaItem): String = when {
    !m.isVideo || m.durationMs <= 0L -> "Photos"
    m.durationMs < 60_000L -> "Under 1 min"
    m.durationMs < 600_000L -> "1\u201310 min"
    else -> "Over 10 min"
}

fun resolutionBucketLabel(pixels: Long): String = when {
    pixels <= 0L -> "Unknown resolution"
    pixels < 1_000_000L -> "Under 1 MP"
    pixels < 8_000_000L -> "1\u20138 MP"
    pixels < 20_000_000L -> "8\u201320 MP"
    else -> "Over 20 MP"
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    else -> String.format(Locale.US, "%.0f kB", bytes / 1024.0)
}

fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(Locale.US, m, s)
}

// ---------------------------------------------------------------- prefs storage

object PrefsStore {
    private const val FILE_NAME = "fotolocale_prefs.json"

    fun load(context: Context): AppPrefs {
        val f = context.getFileStreamPath(FILE_NAME)
        if (f == null || !f.exists()) return AppPrefs()
        return try {
            val o = JSONObject(f.readText())

            val albums = ArrayList<UserAlbum>()
            o.optJSONArray("userAlbums")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val a = arr.getJSONObject(i)
                    val ids = ArrayList<Long>()
                    val ja = a.optJSONArray("ids") ?: JSONArray()
                    for (j in 0 until ja.length()) ids.add(ja.getLong(j))
                    albums.add(UserAlbum(a.getString("id"), a.getString("name"), ids))
                }
            }

            val configs = HashMap<String, AlbumConfig>()
            o.optJSONObject("configs")?.let { co ->
                co.keys().forEach { k ->
                    val c = co.getJSONObject(k)
                    configs[k] = AlbumConfig(c.optBoolean("hideThumb"), c.optBoolean("locked"))
                }
            }

            val sorts = HashMap<String, List<SortRule>>()
            o.optJSONObject("sorts")?.let { so ->
                so.keys().forEach { k ->
                    val ar = so.getJSONArray(k)
                    val rules = ArrayList<SortRule>()
                    for (i in 0 until ar.length()) {
                        val r = ar.getJSONObject(i)
                        val key = runCatching { SortKey.valueOf(r.getString("key")) }.getOrNull()
                        if (key != null) rules.add(SortRule(key, r.getBoolean("asc")))
                    }
                    sorts[k] = rules
                }
            }

            val filters = HashMap<String, List<String>>()
            o.optJSONObject("filters")?.let { fo ->
                fo.keys().forEach { k ->
                    val ar = fo.getJSONArray(k)
                    val types = ArrayList<String>()
                    for (i in 0 until ar.length()) types.add(ar.getString(i))
                    filters[k] = types
                }
            }

            val renames = HashMap<String, String>()
            o.optJSONObject("renames")?.let { ro ->
                ro.keys().forEach { k -> renames[k] = ro.getString(k) }
            }

            val palette = o.optJSONObject("palette")?.let { pj ->
                if (pj.optString("mode") == "custom") {
                    val ca = pj.getJSONArray("colors")
                    val colors = ArrayList<Long>()
                    for (i in 0 until ca.length()) colors.add(ca.getLong(i))
                    PaletteSpec.Custom(colors)
                } else PaletteSpec.SystemDefault
            } ?: PaletteSpec.SystemDefault

            val planned = ArrayList<String>()
            o.optJSONArray("planned")?.let { pa ->
                for (i in 0 until pa.length()) planned.add(pa.getString(i))
            }

            val collapsed = ArrayList<String>()
            o.optJSONArray("collapsed")?.let { ca ->
                for (i in 0 until ca.length()) collapsed.add(ca.getString(i))
            }

            AppPrefs(albums, planned, collapsed, configs, sorts, filters, renames, palette)
        } catch (e: Exception) {
            AppPrefs()
        }
    }

    fun save(context: Context, p: AppPrefs) {
        try {
            val root = JSONObject()

            val ua = JSONArray()
            p.userAlbums.forEach { a ->
                ua.put(JSONObject().apply {
                    put("id", a.id)
                    put("name", a.name)
                    put("ids", JSONArray().also { arr -> a.ids.forEach { arr.put(it) } })
                })
            }
            root.put("userAlbums", ua)
            root.put("planned", JSONArray().also { arr -> p.planned.forEach { arr.put(it) } })
            root.put("collapsed", JSONArray().also { arr -> p.collapsed.forEach { arr.put(it) } })

            val co = JSONObject()
            p.configs.forEach { (k, c) ->
                co.put(k, JSONObject().apply {
                    put("hideThumb", c.hideThumb)
                    put("locked", c.locked)
                })
            }
            root.put("configs", co)

            val so = JSONObject()
            p.sorts.forEach { (k, rules) ->
                so.put(k, JSONArray().also { arr ->
                    rules.forEach { r ->
                        arr.put(JSONObject().apply {
                            put("key", r.key.name)
                            put("asc", r.ascending)
                        })
                    }
                })
            }
            root.put("sorts", so)

            val fo = JSONObject()
            p.filters.forEach { (k, types) ->
                fo.put(k, JSONArray().also { arr -> types.forEach { arr.put(it) } })
            }
            root.put("filters", fo)

            val ro = JSONObject()
            p.renames.forEach { (k, v) -> ro.put(k, v) }
            root.put("renames", ro)

            val pj = JSONObject()
            when (val pal = p.palette) {
                is PaletteSpec.Custom -> {
                    pj.put("mode", "custom")
                    pj.put("colors", JSONArray().also { arr -> pal.colors.forEach { arr.put(it) } })
                }
                PaletteSpec.SystemDefault -> pj.put("mode", "system")
            }
            root.put("palette", pj)

            context.openFileOutput(FILE_NAME, Context.MODE_PRIVATE).use {
                it.write(root.toString(1).toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            // best-effort persistence
        }
    }
}

// ---------------------------------------------------------------- resume store

/**
 * Remembers where each video was left off, so reopening one continues from
 * that spot instead of restarting, the way VLC does.
 *
 * Positions are keyed by a fingerprint of size, duration and name rather than
 * the MediaStore id. The id is reassigned when the library is rescanned or a
 * file is overwritten, which would silently orphan every saved position; the
 * fingerprint stays put across all of that and never writes a file path to
 * disk. Everything is held in memory and flushed to one small JSON file, so a
 * read during playback costs nothing.
 */
/**
 * Player settings that behave like a player's own mode switches: set once,
 * kept for every video until changed, like VLC's repeat mode.
 */
object PlayerPrefs {
    private const val FILE = "fotolocale_player"
    private const val KEY_LOOP = "loop"

    fun loop(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_LOOP, false)

    fun setLoop(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_LOOP, on).apply()
    }
}

object ResumeStore {
    private const val FILE_NAME = "fotolocale_resume.json"

    // Below this, treat it as "barely started" and resume from the beginning:
    // a saved 0:02 is noise, not a bookmark worth interrupting.
    private const val MIN_RESUME_MS = 5_000L

    // Within this of the end, treat the video as finished: clear it so the
    // next open starts fresh rather than resuming two seconds before credits.
    private const val END_GUARD_MS = 10_000L

    private var cache: MutableMap<String, Long>? = null

    fun keyFor(item: MediaItem): String =
        "${item.size}:${item.durationMs}:${item.name}"

    private fun load(context: Context): MutableMap<String, Long> {
        cache?.let { return it }
        val map = HashMap<String, Long>()
        val f = context.getFileStreamPath(FILE_NAME)
        if (f != null && f.exists()) {
            try {
                val o = JSONObject(f.readText())
                o.keys().forEach { k -> map[k] = o.getLong(k) }
            } catch (e: Exception) {
                // corrupt or partial file: start clean rather than crash
            }
        }
        cache = map
        return map
    }

    private fun flush(context: Context, map: Map<String, Long>) {
        try {
            val root = JSONObject()
            map.forEach { (k, v) -> root.put(k, v) }
            context.openFileOutput(FILE_NAME, Context.MODE_PRIVATE).use {
                it.write(root.toString().toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            // best-effort persistence
        }
    }

    /** The saved position for this video, or 0 if none is worth resuming. */
    fun positionFor(context: Context, item: MediaItem): Long =
        load(context)[keyFor(item)]?.takeIf { it >= MIN_RESUME_MS } ?: 0L

    /**
     * Records progress. A position near the start is not stored and a position
     * near the end clears any existing bookmark, so a fully watched video does
     * not stay flagged as half-watched. [durationMs] is the live length from
     * the player, which is more reliable than the scanned metadata.
     */
    fun save(context: Context, item: MediaItem, positionMs: Long, durationMs: Long) {
        val map = load(context)
        val key = keyFor(item)
        val nearEnd = durationMs > 0 && positionMs >= durationMs - END_GUARD_MS
        if (positionMs < MIN_RESUME_MS || nearEnd) {
            if (map.remove(key) == null) return
        } else {
            if (map[key] == positionMs) return
            map[key] = positionMs
        }
        flush(context, map)
    }

    /** Forget one video's position, e.g. when it plays to the end. */
    fun clear(context: Context, item: MediaItem) {
        val map = load(context)
        if (map.remove(keyFor(item)) != null) flush(context, map)
    }
}
