// ════════════════════════════════════════════════════════════════════════════════════════════════
//                                      LIBRARY ACTIONS
// ════════════════════════════════════════════════════════════════════════════════════════════════
// Whole-library jobs (like LibraryActions on the desktop):
//   refresh / relink missing / recalculate durations      import files / import a folder as a playlist
//   remove songs from the library / clear library         rename an artist, album or genre everywhere
// Slow jobs run on a background thread (Dispatchers.IO); the popups and state updates go back to the main thread.

package com.example.musicplayer4.ui.actions

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.example.musicplayer4.core.PathTools
import com.example.musicplayer4.core.TagKind
import com.example.musicplayer4.data.FolderIndex
import com.example.musicplayer4.ui.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class LibraryActions(private val vm: MainViewModel) {

    private val lib get() = vm.library

    // ───────────────────────────────── checking the files ─────────────────────────────────

    fun refresh() {
        vm.rescanMissing { missing ->
            vm.toast(if (missing == 0) "All ${lib.songs.size} songs found." else "$missing song(s) are missing (marked ⚠).")
        }
    }

    /** Look for missing songs by FILE NAME anywhere under the Music folder and fix their paths. */
    fun relinkMissing() {
        vm.busy = "Searching for missing songs…"
        val wanted = lib.allSongs().map { it.id to it.path }                       // copied here: the library is only touched on the main thread
        vm.viewModelScope.launch {
            val fixes = withContext(Dispatchers.IO) {
                val index = vm.files.indexByName()
                wanted.filter { (_, path) -> !vm.files.exists(path) }
                    .mapNotNull { (id, path) -> index[PathTools.fileName(path).lowercase()]?.let { id to vm.files.relative(it) } }
            }
            lib.batch { fixes.forEach { (id, path) -> lib.setPath(id, path) } }
            vm.busy = null
            vm.reload()
            vm.toast(if (fixes.isEmpty()) "No missing songs could be relinked." else "Relinked ${fixes.size} song(s).")
        }
    }

    fun recalculateDurations() {
        vm.busy = "Reading song lengths…"
        val songs = lib.allSongs().map { Triple(it.id, it.path, it.duration) }
        vm.viewModelScope.launch {
            val changes = withContext(Dispatchers.IO) {
                songs.mapNotNull { (id, path, old) ->
                    val f = vm.files.file(path)
                    if (!f.isFile) null else vm.files.duration(f).takeIf { it > 0 && it != old }?.let { id to it }
                }
            }
            lib.batch { changes.forEach { (id, d) -> lib.setDuration(id, d) } }
            vm.busy = null
            vm.reload()
            vm.toast("Updated ${changes.size} duration(s).")
        }
    }

    // ───────────────────────────────── update files from the library ─────────────────────────────────

    /** Update the files of the selected songs. */
    fun updateSelectedFiles() {
        val ids = vm.selectedIds()
        if (ids.isEmpty()) { vm.toast("Select at least one song first."); return }
        updateFiles(ids)
    }

    /** Update every song's file (asks first: it rewrites many files). */
    fun updateAllFiles() {
        vm.confirm("Update all song files",
            "Write the library's title / artist / album / genre into every MP3 and rename every file to its song title?\n\n" +
                "${lib.songs.size} song(s). Other formats are only renamed.") { updateFiles(lib.songs.keys.toList()) }
    }

    /**
     * For each song: write the library's title / artist / album / genre into the file's tags (MP3 only) and
     * rename the file to "<title>.<ext>". File work runs in the background, library edits on the main thread.
     */
    fun updateFiles(ids: List<String>) {
        val cur = vm.session.current
        vm.stopIfCurrentGone(cur != null && cur in ids)                           // never rewrite the file that is playing
        vm.busy = "Updating ${ids.size} file(s)…"
        val songs = ids.mapNotNull { lib.song(it) }.map { it.copy(artists = it.artists.toMutableList(), albums = it.albums.toMutableList(), genres = it.genres.toMutableList()) }
        vm.viewModelScope.launch {
            val results = withContext(Dispatchers.IO) { songs.map { it.id to vm.files.updateSongFile(it) } }
            lib.batch { results.forEach { (id, r) -> r.newPath?.let { lib.setPath(id, it) } } }
            vm.busy = null
            vm.reload()
            val tagged = results.count { it.second.tagsWritten }
            val unsupported = results.count { it.second.tagsUnsupported }
            val renamed = results.count { it.second.newPath != null }
            val failed = results.filter { it.second.error != null }
            vm.showMessage("Update finished", buildString {
                append("Tags written into $tagged MP3 file(s).\nRenamed $renamed file(s).")
                if (unsupported > 0) append("\n$unsupported file(s) are not MP3: Android cannot write their tags, they were only renamed.")
                if (failed.isNotEmpty()) append("\n\nFailed (${failed.size}):\n" + failed.take(8).joinToString("\n") { "• ${lib.song(it.first)?.title}: ${it.second.error}" })
            })
        }
    }

    // ───────────────────────────────────── importing ─────────────────────────────────────

    /** Files picked with the system file picker. */
    fun importFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        askTags { useTags -> runImport(uris.map { it to (vm.files.describe(it).first) }, null, useTags) }
    }

    /** A picked folder: its audio files are imported and put into a playlist named after the folder. */
    fun importFolder(tree: Uri) {
        val (folderName, files) = vm.files.listAudioInTree(tree)
        if (files.isEmpty()) { vm.showMessage("Nothing to import", "No audio files were found directly inside that folder."); return }
        askTags { useTags -> runImport(files, folderName, useTags) }
    }

    private fun askTags(then: (Boolean) -> Unit) {
        vm.choose("Import", listOf("Use tags found in the files", "Use file names only")) { then(it.startsWith("Use tags")) }
    }

    // What the check found for each picked file.
    private class Item(val uri: Uri, val name: String)
    private class Reuse(val item: Item, val file: File)                       // identical file already in the folder, not in the library
    private class Ask(val item: Item, val reason: String, val existingSongId: String?)   // importing would make a COPY
    private class Plan(val fresh: List<Item>, val reuse: List<Reuse>, val ask: List<Ask>)

    /** Compare the picked files with what is ALREADY in the Music folder (not just the library list). */
    private fun classify(items: List<Item>): Plan {
        val index = FolderIndex(vm.files)
        val fresh = mutableListOf<Item>(); val reuse = mutableListOf<Reuse>(); val ask = mutableListOf<Ask>()
        val taken = HashSet<String>()                                          // folder files already attached in THIS import
        val hashes = HashMap<String, String?>()                                // uri -> sha1, only computed when needed
        fun hashOf(i: Item) = hashes.getOrPut(i.uri.toString()) { vm.files.sha1(i.uri) }
        val freshBySize = HashMap<Long, MutableList<Item>>()

        for (item in items) {
            val size = vm.files.describe(item.uri).second
            val identical = index.findIdentical(size) { hashOf(item) }
            when {
                identical != null && identical.absolutePath in taken ->
                    ask += Ask(item, "selected more than once", null)
                identical != null -> {
                    val song = lib.findByPath(vm.files.relative(identical))
                    if (song == null) { reuse += Reuse(item, identical); taken += identical.absolutePath }
                    else ask += Ask(item, "same file as '${song.title}' (already in the library)", song.id)
                }
                freshBySize[size]?.any { hashOf(it) == hashOf(item) } == true ->
                    ask += Ask(item, "selected more than once", null)
                index.findSameName(item.name) != null ->
                    ask += Ask(item, "a different file with this name is already in the library folder", null)
                else -> { fresh += item; freshBySize.getOrPut(size) { mutableListOf() } += item }
            }
        }
        return Plan(fresh, reuse, ask)
    }

    private fun runImport(picked: List<Pair<Uri, String>>, playlistName: String?, useTags: Boolean) {
        vm.busy = "Checking ${picked.size} file(s) against the library folder…"
        vm.viewModelScope.launch {
            val plan = withContext(Dispatchers.IO) { classify(picked.map { Item(it.first, it.second) }) }
            vm.busy = null
            if (plan.ask.isEmpty()) {
                execute(plan, allowCopies = false, playlistName, useTags)
            } else {                                                           // ask ONCE, listing every would-be copy
                val shown = plan.ask.take(15).joinToString("\n") { "${it.item.name}  -  ${it.reason}" } +
                    if (plan.ask.size > 15) "\n…and ${plan.ask.size - 15} more." else ""
                vm.confirmYesNo(
                    "Copies found",
                    "${plan.ask.size} file(s) already exist in the library folder:\n\n$shown\n\n" +
                        "Import them as copies anyway?\nYes = import as copies\nNo = skip them (everything else is still imported)",
                    onYes = { execute(plan, allowCopies = true, playlistName, useTags) },
                    onNo = { execute(plan, allowCopies = false, playlistName, useTags) },
                )
            }
        }
    }

    private fun execute(plan: Plan, allowCopies: Boolean, playlistName: String?, useTags: Boolean) {
        vm.busy = "Importing…"
        val toCopy = plan.fresh + (if (allowCopies) plan.ask.map { it.item } else emptyList())
        vm.viewModelScope.launch {
            // slow part (copying, reading tags) in the background ...
            val prepared = withContext(Dispatchers.IO) {
                val copied = toCopy.mapNotNull { item -> vm.files.copyFromUri(item.uri, item.name) }
                val reused = plan.reuse.map { it.file }
                (copied + reused).map { it to vm.files.readMeta(it) } to (toCopy.size - copied.size)
            }
            val (files, failed) = prepared
            // ... then the library is edited on the main thread (one save)
            val ids = mutableListOf<String>()
            lib.batch {
                for ((file, meta) in files) {
                    ids += if (useTags) lib.addSong(vm.files.relative(file), meta.durationSeconds, meta.title, meta.artists, meta.albums, meta.genres)
                           else lib.addSong(vm.files.relative(file), meta.durationSeconds)
                }
                if (!allowCopies) plan.ask.forEach { a -> a.existingSongId?.let { ids += it } }
                if (playlistName != null && ids.isNotEmpty()) {
                    var final = playlistName; var n = 2
                    while (!lib.validPlaylistName(final)) final = "$playlistName ($n)".also { n++ }
                    lib.createPlaylist(final, ids.distinct())
                }
            }
            vm.busy = null
            vm.reload()
            vm.showMessage("Import finished", buildString {
                append("Added ${files.size - plan.reuse.size} song(s).")
                if (plan.reuse.isNotEmpty()) append("\nAttached ${plan.reuse.size} file(s) that were already in the library folder (nothing copied).")
                if (!allowCopies && plan.ask.isNotEmpty()) append("\nSkipped ${plan.ask.size} file(s) that would have been copies.")
                if (failed > 0) append("\nFailed: $failed.")
            })
        }
    }

    // ───────────────────────────────────── removing ─────────────────────────────────────

    /** Remove the selected songs from the library (and every playlist) AND delete their audio files from the Music folder. */
    fun removeSelected() {
        val ids = vm.selectedIds()
        if (ids.isEmpty()) { vm.toast("Select at least one song first."); return }
        vm.confirm("Remove from library", "Remove ${ids.size} song(s) from the library and every playlist?\n\nThis permanently DELETES their audio files.") {
            vm.stopIfCurrentGone(vm.session.remove(ids))
            val paths = ids.mapNotNull { lib.song(it)?.path }
            lib.batch { ids.forEach { lib.removeSong(it) } }
            paths.forEach { vm.files.delete(it) }
            vm.clearSelection(); vm.reload()
        }
    }

    fun clearLibrary() {
        vm.confirm("Clear library", "Remove ALL songs and playlists from the library?\n\nThis permanently DELETES the audio files in the Music folder. Files outside it are not touched.\n\nThis cannot be undone.") {
            val everything = lib.songs.keys.toList()
            val paths = lib.allSongs().map { it.path }
            vm.stopIfCurrentGone(vm.session.remove(everything))
            lib.clearAll()
            val deleted = paths.count { vm.files.delete(it) }
            vm.view.source = com.example.musicplayer4.core.Source.All
            vm.session.playlist = null
            vm.reload()
            vm.showMessage("Library cleared", "Deleted $deleted audio file(s).")
        }
    }

    // ───────────────────────────────────── tags everywhere ─────────────────────────────────────

    fun renameTag(kind: TagKind) {
        val name = kind.name.lowercase()
        val options = lib.allTagValues(kind)
        if (options.isEmpty()) { vm.toast("No ${name}s in the library yet."); return }
        vm.choose("Rename a $name", options) { old ->
            vm.ask("Rename $name", "New name", old) { new ->
                if (new.isEmpty() || new == old) return@ask
                if (!lib.validName(new)) { vm.showMessage("Invalid name", "The name cannot contain  < > : \" / \\ | ? *"); return@ask }
                val n = lib.renameTagEverywhere(kind, old, new)
                vm.toast("Renamed on $n song(s).")
                vm.reload()
            }
        }
    }
}
