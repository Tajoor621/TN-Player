package com.tplayer.mediaplayer.data

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.PriorityQueue

/** Storage identity is part of the key: two SD cards may have the same folder names. */
data class IndexedFolder(val volume: String, val path: String) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/').ifBlank { storageName }
    val storageName: String get() = if (volume in setOf("external", "external_primary")) "Internal storage" else "Storage $volume"
    val displayPath: String get() = "$storageName / $path"
    fun parent(): IndexedFolder? {
        val trimmed = path.trimEnd('/')
        return if (trimmed.isEmpty()) null else copy(path = trimmed.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" })
    }
}
enum class MediaViewMode(val label: String) { ALL_FOLDERS("All folders"), FILES("Files"), FOLDERS("Folders") }
enum class MediaSort(val label: String) {
    TITLE("Title"), DATE("Date"), PLAYED("Played time"), STATUS("Status"), LENGTH("Length"), SIZE("Size"),
    RESOLUTION("Resolution"), PATH("Path"), FRAME_RATE("Capture frame rate"), TYPE("Type")
}
data class LibraryDisplay(
    val mode: MediaViewMode = MediaViewMode.FOLDERS, val grid: Boolean = false,
    val sort: MediaSort = MediaSort.TITLE, val descending: Boolean = false,
    val duration: Boolean = true, val size: Boolean = true, val resolution: Boolean = false,
    val path: Boolean = false, val date: Boolean = false, val played: Boolean = false,
    val frameRate: Boolean = false, val type: Boolean = false, val minimumSeconds: Int = 0
)
data class CatalogEntry(
    val uri: String, val title: String, val folder: IndexedFolder, val mime: String = "", val bytes: Long = 0,
    val duration: Long = 0, val date: Long = 0, val width: Int = 0, val height: Int = 0,
    val frameRate: Float = 0f, val lastPlayed: Long = 0, val state: Int = 0, val artwork: String? = null,
    val count: Int = 0, val resumeAt: Long = 0
) {
    val directory get() = count > 0
    fun item(display: LibraryDisplay): LibraryItem {
        val fields = mutableListOf<String>()
        if (directory) fields += "$count media ${if (count == 1) "file" else "files"}"
        else {
            if (display.duration) fields += "%d:%02d".format(duration / 60000, duration / 1000 % 60)
            if (display.resolution && width > 0 && height > 0) fields += "${width}×$height"
            if (display.frameRate) fields += if (frameRate > 0) "%.1f capture fps".format(frameRate) else "Capture fps unknown"
            if (display.type) fields += mime.ifBlank { "Unknown type" }
            if (lastPlayed > 0) fields += if (resumeAt > 0) "Resume ${mediaTime(resumeAt)}" else "Played · start from beginning"
            else if (display.played) fields += "Unplayed"
        }
        if (display.size) fields += "%.1f MB".format(bytes / 1_000_000.0)
        if (display.date && date > 0) fields += java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT).format(java.util.Date(date))
        // Disambiguate duplicate folder names even when the optional path field is off.
        if (directory || display.path) fields += folder.displayPath
        return LibraryItem(uri, title, fields.joinToString(" · "), mime, artwork, if (directory) folder else null)
    }
}
data class CatalogPage(val entries: List<CatalogEntry>, val total: Int, val nextOffset: Int) {
    val hasMore get() = nextOffset < total
}

/** Selection and sorting are independent of the provider's SQL dialect. Only a page prefix is retained. */
class CatalogCollector(private val display: LibraryDisplay, private val current: IndexedFolder?,
    private val query: String, private val hidden: Boolean, private val offset: Int, private val pageSize: Int) {
    init { require(offset >= 0 && pageSize in 1..1000); require(offset <= Int.MAX_VALUE - pageSize) }
    private val order = comparator(display)
    private val files = PriorityQueue<CatalogEntry>(pageSize, Comparator { a, b -> order.compare(b, a) })
    private val folders = mutableMapOf<IndexedFolder, CatalogEntry>()
    private var totalFiles = 0
    private fun keep(entry: CatalogEntry) {
        totalFiles++
        if (files.size < offset + pageSize) files.add(entry)
        else if (order.compare(entry, files.peek()) < 0) { files.poll(); files.add(entry) }
    }
    fun add(entry: CatalogEntry) {
        if (!hidden && (entry.title.startsWith('.') || entry.folder.path.split('/').any { it.startsWith('.') })) return
        if (entry.duration < display.minimumSeconds * 1000L) return
        if (display.mode == MediaViewMode.FILES && current != null && entry.folder != current) return
        val key: IndexedFolder? = when {
            display.mode == MediaViewMode.FILES -> null
            display.mode == MediaViewMode.FOLDERS -> if (current == null) entry.folder else null
            current == null -> entry.folder.copy(path = "")
            entry.folder.volume != current.volume || !entry.folder.path.startsWith(current.path) -> return
            else -> entry.folder.path.removePrefix(current.path).substringBefore('/').takeIf { it.isNotEmpty() }
                ?.let { current.copy(path = current.path + it + "/") }
        }
        if (display.mode == MediaViewMode.FOLDERS && current != null && entry.folder != current) return
        if (key != null) {
            val old = folders[key]
            folders[key] = if (old == null) entry.copy(uri = "tnfolder:${key.volume}:${key.path}", title = key.name, folder = key, count = 1, mime = "", artwork = null)
                else old.copy(count = old.count + 1, bytes = old.bytes + entry.bytes, duration = old.duration + entry.duration,
                    date = maxOf(old.date, entry.date), width = if (entry.width.toLong() * entry.height > old.width.toLong() * old.height) entry.width else old.width,
                    height = if (entry.width.toLong() * entry.height > old.width.toLong() * old.height) entry.height else old.height,
                    lastPlayed = maxOf(old.lastPlayed, entry.lastPlayed), state = maxOf(old.state, entry.state), frameRate = maxOf(old.frameRate, entry.frameRate))
        } else if (entry.title.contains(query, true)) keep(entry)
    }
    fun finish(): CatalogPage {
        val directories = folders.values.filter { it.title.contains(query, true) || it.folder.displayPath.contains(query, true) }
        // Folders stay ahead of files. A page crossing the boundary uses the correct file offset.
        val all = (directories.sortedWith(order) + files.sortedWith(order)).drop(offset).take(pageSize)
        val total = directories.size + totalFiles
        return CatalogPage(all, total, minOf(offset + all.size, total))
    }
    companion object {
        fun comparator(display: LibraryDisplay): Comparator<CatalogEntry> {
            val primary = Comparator<CatalogEntry> { a, b -> when (display.sort) {
                MediaSort.TITLE -> a.title.lowercase(Locale.ROOT).compareTo(b.title.lowercase(Locale.ROOT))
                MediaSort.DATE -> a.date.compareTo(b.date)
                MediaSort.PLAYED -> a.lastPlayed.compareTo(b.lastPlayed)
                MediaSort.STATUS -> a.state.compareTo(b.state)
                MediaSort.LENGTH -> a.duration.compareTo(b.duration)
                MediaSort.SIZE -> a.bytes.compareTo(b.bytes)
                MediaSort.RESOLUTION -> (a.width.toLong() * a.height).compareTo(b.width.toLong() * b.height)
                MediaSort.PATH -> a.folder.displayPath.lowercase(Locale.ROOT).compareTo(b.folder.displayPath.lowercase(Locale.ROOT))
                MediaSort.FRAME_RATE -> a.frameRate.compareTo(b.frameRate)
                MediaSort.TYPE -> a.mime.compareTo(b.mime)
            } }
            return (if (display.descending) Comparator<CatalogEntry> { a, b -> primary.compare(b, a) } else primary)
                .thenBy { it.title.lowercase(Locale.ROOT) }.thenBy { it.uri }
        }
    }
}

class MediaCatalog(private val context: Context) {
    /** null = a single, globally sorted audio + video catalogue. A denied source cannot hide the other. */
    suspend fun page(video: Boolean?, display: LibraryDisplay, folder: IndexedFolder?, query: String,
        hidden: Boolean, history: List<History>, offset: Int = 0, pageSize: Int = 200): CatalogPage = withContext(Dispatchers.IO) {
        val collector = CatalogCollector(display, folder, query, hidden, offset, pageSize)
        val recent = history.associateBy { it.uri }
        var successes = 0
        var error: Exception? = null
        for (kind in if (video == null) listOf(true, false) else listOf(video)) {
            try {
                scan(kind, display, folder, recent, collector); successes++
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (video != null) throw e
                android.util.Log.w("TNPlayerStorage", "One media source unavailable", e)
                error = e
            }
        }
        if (successes == 0) throw error ?: IllegalStateException("No media source available.")
        collector.finish()
    }

    private suspend fun scan(video: Boolean, display: LibraryDisplay, folder: IndexedFolder?, recent: Map<String, History>, collector: CatalogCollector) {
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val files = MediaStore.Files.getContentUri("external")
        val common = listOf("_id", "_display_name", "_size", "mime_type", "date_modified")
        val location = if (Build.VERSION.SDK_INT >= 29) listOf("relative_path", "volume_name") else listOf("_data")
        val basic = common + location
        val typed = basic + "duration"
        val rich = typed + (if (video) listOf("width", "height") + (if (Build.VERSION.SDK_INT >= 30) listOf("capture_framerate") else emptyList()) else listOf("album_id"))
        val scoped = Build.VERSION.SDK_INT >= 29 && folder != null && folder.path.isNotBlank()
        val selection = if (!scoped) null else if (display.mode == MediaViewMode.ALL_FOLDERS)
            "volume_name = ? AND relative_path LIKE ? ESCAPE '!'" else "volume_name = ? AND relative_path = ?"
        val arguments = if (!scoped || folder == null) null else arrayOf(folder.volume, if (display.mode == MediaViewMode.ALL_FOLDERS)
            folder.path.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%" else folder.path)

        fun query(source: android.net.Uri, projection: List<String>, clause: String?, args: Array<String>?): android.database.Cursor? =
            try { context.contentResolver.query(source, projection.toTypedArray(), clause, args, "_id DESC") }
            catch (e: SecurityException) { throw e }
            catch (e: RuntimeException) {
                android.util.Log.w("TNPlayerStorage", "Media query rejected; trying a compatible projection", e)
                null
            }
        val seen = mutableSetOf<Pair<String, Long>>()
        suspend fun read(cursor: android.database.Cursor, fromFiles: Boolean, unclassifiedOnly: Boolean = false): Int = cursor.use { c ->
            var rows = 0
            val columns = c.columnNames.withIndex().associate { it.value to it.index }
            fun string(name: String) = (columns[name] ?: -1).takeIf { it >= 0 }?.let { if (c.isNull(it)) "" else c.getString(it) }.orEmpty()
            fun number(name: String) = (columns[name] ?: -1).takeIf { it >= 0 }?.let { if (c.isNull(it)) 0L else c.getLong(it) } ?: 0L
            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val name = string("_display_name").ifBlank { "Untitled" }
                val mime = string("mime_type")
                if (fromFiles) {
                    val type = number("media_type")
                    if (unclassifiedOnly && type != 0L) continue
                    val kind = com.tplayer.mediaplayer.playback.PlaybackPolicy.mediaKind(name, mime)
                    if (type != (if (video) 3L else 2L)) {
                        if (type != 0L || kind != (if (video) com.tplayer.mediaplayer.playback.PlaybackPolicy.MediaKind.VIDEO else com.tplayer.mediaplayer.playback.PlaybackPolicy.MediaKind.AUDIO)) continue
                    }
                }
                val id = number("_id")
                if (id <= 0) continue
                val volume = if (Build.VERSION.SDK_INT >= 29) string("volume_name").ifBlank { "external_primary" } else "external"
                if (!seen.add(volume to id)) continue
                rows++
                val path = if (Build.VERSION.SDK_INT >= 29) string("relative_path") else string("_data").substringBeforeLast('/', "").trimStart('/')
                val key = IndexedFolder(volume, path.trim('/').let { if (it.isEmpty()) "" else "$it/" })
                val uri = ContentUris.withAppendedId(if (fromFiles) files else collection, id).toString()
                val prior = recent[uri]
                val duration = number("duration").coerceAtLeast(0)
                val state = if (prior == null) 0 else if (prior.duration > 0 && prior.position > 0 && prior.position >= prior.duration - minOf(5000, prior.duration / 20)) 2 else 1
                val rate = string("capture_framerate").toFloatOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0f
                collector.add(CatalogEntry(uri, name, key, mime, number("_size").coerceAtLeast(0), duration, number("date_modified") * 1000L,
                    number("width").toInt(), number("height").toInt(), rate, prior?.updatedAt ?: 0, state,
                    if (!video && number("album_id") > 0) "content://media/$volume/audio/albumart/${number("album_id")}" else null,
                    resumeAt = prior?.let { com.tplayer.mediaplayer.playback.PlaybackPolicy.resumePosition(it.position, it.duration) } ?: 0))
            }
            rows
        }

        // Prefer native audio/video URIs. Retry without provider-specific sort/metadata/selection before falling back to Files.
        var cursor = query(collection, rich, selection, arguments)
        if (cursor == null && scoped) cursor = query(collection, rich, null, null)
        if (cursor == null) cursor = query(collection, typed, null, null)
        if (cursor == null) cursor = query(collection, basic, null, null)
        if (cursor == null) cursor = query(collection, common, null, null)
        val available = cursor != null
        val count = cursor?.let { read(it, false) } ?: 0
        if (count > 0) {
            // A typed table may have hundreds of songs while also missing uncommon recordings.
            // Supplement it with accessible, unclassified media rows without duplicates.
            val extras = try {
                query(files, basic + "media_type", "media_type = ?", arrayOf("0"))
            } catch (_: SecurityException) { null }
            if (extras != null) read(extras, true, unclassifiedOnly = true)
            return
        }
        // An empty scoped query may be a vendor path normalization issue.
        if (scoped && available) {
            val unscoped = query(collection, typed, null, null)
            if (unscoped != null && read(unscoped, false) > 0) return
        }
        // Some vendors don't expose every indexed recording through the typed media table.
        // Files respects the same Android permissions and includes accessible MIME/extension metadata.
        val fallback = try {
            query(files, basic + "media_type", null, null) ?: query(files, common + "media_type", null, null)
        } catch (e: SecurityException) { if (available) null else throw e }
        if (fallback != null) read(fallback, true)
        else check(available) { "Android's media index is unavailable. Choose a storage folder instead." }
    }
}
