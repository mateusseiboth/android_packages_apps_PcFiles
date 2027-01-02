package org.lineageos.pcfiles.core

import java.util.Locale

/**
 * A root of another app's documents provider (DocumentsContract.Root): Google Drive, Nextcloud, Dropbox, Termux.
 * [documentId] is the root's top folder; a root without one only offers recents or search. [isAdvanced] is
 * Root.FLAG_ADVANCED, which DocumentsUI also hides.
 */
data class ProviderRoot(
    val authority: String,
    val rootId: String,
    val documentId: String?,
    val title: String,
    val summary: String = "",
    val packageName: String = "",
    val isLocalOnly: Boolean = false,
    val isAdvanced: Boolean = false,
    val supportsCreate: Boolean = false,
) {
    val key: String get() = "$authority/$rootId"
}

object ProviderRoots {
    /**
     * The system's storage, media, downloads and MTP providers: Files shows those folders and devices itself. Also
     * left out: the bug reports and system traces of the developer tools, and DocumentsUI's archive browser (zip
     * files open in Files).
     */
    private val NATIVE_AUTHORITIES = setOf(
        "com.android.externalstorage.documents",
        "com.android.providers.media.documents",
        "com.android.providers.downloads.documents",
        "com.android.mtp.documents",
        "com.android.shell.documents",
        "com.android.traceur.documents",
        "com.android.documentsui.archives",
    )

    /** Files' own providers that the sidebar lists like another app's: the audio CDs (README, "Audio CDs"). */
    private val LISTED_OWN_AUTHORITIES = setOf(AudioCds.AUTHORITY)

    fun isNative(authority: String, packageName: String, ownPackage: String): Boolean =
        authority !in LISTED_OWN_AUTHORITIES &&
            (authority in NATIVE_AUTHORITIES || packageName == ownPackage || authority.startsWith("$ownPackage."))

    fun browsable(roots: List<ProviderRoot>): List<ProviderRoot> =
        roots.filterNot { it.isAdvanced || it.documentId.isNullOrEmpty() }

    fun visible(roots: List<ProviderRoot>, hidden: Set<String>): List<ProviderRoot> = roots.filterNot { it.key in hidden }

    /**
     * The folder name of each root under ~/mnt, by key: its title, "title (summary)" when titles repeat, and a
     * number after it while the name is [taken] (case does not matter, like the share names).
     */
    fun mountNames(roots: List<ProviderRoot>, taken: Set<String>): Map<String, String> {
        val counts = roots.groupingBy { fold(baseName(it)) }.eachCount()
        val used = taken.map(::fold).toMutableSet()
        return roots.associate { root ->
            val base = baseName(root)
            val wanted = ShareNames.mountName("${root.title} (${root.summary})")
                .takeIf { (counts[fold(base)] ?: 0) > 1 && root.summary.isNotBlank() } ?: base
            val name = generateSequence(1) { it + 1 }.map { n -> wanted.takeIf { n == 1 } ?: "$wanted $n" }.first { fold(it) !in used }
            used += fold(name)
            root.key to name
        }
    }

    private fun baseName(root: ProviderRoot): String =
        ShareNames.mountName(root.title).ifEmpty { ShareNames.mountName(root.rootId) }

    private fun fold(name: String): String = name.lowercase(Locale.ROOT)
}

/** The keys of the roots the person hid from the sidebar: one per line, percent coded. */
object HiddenRoots {
    fun encode(keys: Set<String>): String = keys.sorted().joinToString("\n", transform = PercentCoding::encode)

    fun parse(text: String): Set<String> = text.lines().filter { it.isNotBlank() }.mapNotNull(PercentCoding::decode).toSet()
}

/** One document of a provider (DocumentsContract.Document) and what its flags allow. [size] -1 is unknown. */
data class ProviderDocument(
    val documentId: String,
    val displayName: String,
    val mimeType: String,
    val size: Long = -1,
    val modified: Long = 0,
    val canWrite: Boolean = false,
    val canDelete: Boolean = false,
    val canRename: Boolean = false,
    val canMove: Boolean = false,
    val canCreate: Boolean = false,
    val hasThumbnail: Boolean = false,
    val isVirtual: Boolean = false,
    val exportMime: String? = null,
) {
    val isDirectory: Boolean get() = mimeType == DIRECTORY_MIME

    companion object {
        const val DIRECTORY_MIME = "vnd.android.document/directory"
    }
}

/** A document under the name its folder shows (unique in the folder, with an export's extension). */
data class NamedDocument(val name: String, val document: ProviderDocument)

object DocumentNames {
    private const val MAX_BYTES = 255
    private val FORBIDDEN = Regex("[/\u0000]")
    private val RESERVED = setOf("", ".", "..")

    /** A name a folder can hold: no "/" or NUL, not "." or "..", at most 255 bytes of UTF-8. */
    fun sanitize(name: String): String {
        val clean = FORBIDDEN.replace(name, "_").takeUnless { it in RESERVED } ?: "_"
        return generateSequence(clean) { it.dropLast(1) }.first { it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES }
    }

    /**
     * The names of a folder's documents in order. A virtual document (Google Docs) shows as its export, with the
     * export's extension, and is left out when it has none; a repeated name gets " (2)", " (3)" before its extension.
     */
    fun assign(documents: List<ProviderDocument>): List<NamedDocument> {
        val used = HashSet<String>()
        return documents.filterNot { it.isVirtual && it.exportMime == null }.map { document ->
            val wanted = fileNameOf(document)
            val (base, extension) = Paths.splitExtension(wanted)
            val suffix = extension.takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
            val name = generateSequence(1) { it + 1 }.map { n -> wanted.takeIf { n == 1 } ?: "$base ($n)$suffix" }.first { it !in used }
            used += name
            NamedDocument(name, document)
        }
    }

    /** The display name to give [document] when it is renamed to [newName]: a virtual one loses its export's extension. */
    fun displayNameFor(newName: String, document: ProviderDocument): String {
        val extension = document.exportMime?.takeIf { document.isVirtual }?.let(ExportTypes::extensionOf) ?: return newName
        return newName.removeSuffix(".$extension").takeIf { it != newName && it.isNotEmpty() } ?: newName
    }

    private fun fileNameOf(document: ProviderDocument): String {
        val name = sanitize(document.displayName)
        val extension = document.exportMime?.takeIf { document.isVirtual }?.let(ExportTypes::extensionOf) ?: return name
        return name.takeIf { it.endsWith(".$extension", ignoreCase = true) } ?: sanitize("$name.$extension")
    }
}

/** The type a virtual document is read as: office formats first, then PDF, then anything offered. */
object ExportTypes {
    private val EXTENSIONS: List<Pair<String, String>> = listOf(
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/vnd.oasis.opendocument.text" to "odt",
        "application/vnd.oasis.opendocument.spreadsheet" to "ods",
        "application/vnd.oasis.opendocument.presentation" to "odp",
        "application/pdf" to "pdf",
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/svg+xml" to "svg",
        "text/csv" to "csv",
        "text/plain" to "txt",
        "text/html" to "html",
        "application/zip" to "zip",
    )
    private val BY_MIME: Map<String, String> = EXTENSIONS.toMap()

    fun choose(offered: List<String>): String? =
        EXTENSIONS.map { it.first }.firstOrNull { it in offered } ?: offered.firstOrNull()

    fun extensionOf(mime: String): String? = BY_MIME[mime]
}

/**
 * What a provider's folders were seen to hold, by path inside its mounted folder ("/" and "/a/b"). Ids stay until
 * the item goes; a listing is trusted for [freshMillis], since FUSE asks for every name right after listing a folder.
 */
class DocumentTree(root: ProviderDocument, private val clock: () -> Long, private val freshMillis: Long = FRESH_MILLIS) {
    private data class Listing(val names: List<String>, val at: Long, val isStale: Boolean = false)

    private val entries = HashMap<String, NamedDocument>().apply { put("/", NamedDocument("", root)) }
    private val listings = HashMap<String, Listing>()

    @Synchronized
    fun record(folder: String, documents: List<ProviderDocument>): List<NamedDocument> {
        val named = DocumentNames.assign(documents)
        val names = named.map { it.name }
        listings[folder]?.names.orEmpty().filterNot { it in names }.forEach { removeBelow(Paths.child(folder, it), withItself = true) }
        named.forEach { item ->
            val path = Paths.child(folder, item.name)
            entries[path]?.takeIf { it.document.documentId != item.document.documentId }?.let {
                removeBelow(path, withItself = false)
                listings.remove(path)
            }
            entries[path] = item
        }
        listings[folder] = Listing(names, clock())
        return named
    }

    /** The folder's documents while its listing is fresh, else null. */
    @Synchronized
    fun listing(folder: String): List<NamedDocument>? =
        listings[folder]?.takeIf(::isFresh)?.names?.mapNotNull { entries[Paths.child(folder, it)] }

    @Synchronized
    fun entry(path: String): NamedDocument? = entries[path]

    /** Whether what is known about [path] comes from a fresh listing of its folder; the root always is. */
    @Synchronized
    fun isFresh(path: String): Boolean {
        val parent = Paths.parent(path) ?: return true
        return listings[parent]?.let(::isFresh) == true && entries.containsKey(path)
    }

    @Synchronized
    fun idOf(path: String): String? = entries[path]?.document?.documentId

    /** A document just created at [path]: known at once, and in its folder's listing. */
    @Synchronized
    fun put(path: String, document: ProviderDocument) {
        val name = Paths.name(path)
        entries[path] = NamedDocument(name, document)
        val parent = Paths.parent(path) ?: return
        listings[parent]?.let { listings[parent] = it.copy(names = (it.names - name) + name) }
    }

    @Synchronized
    fun invalidate(folder: String) {
        listings[folder]?.let { listings[folder] = it.copy(isStale = true) }
    }

    @Synchronized
    fun forget(path: String) {
        removeBelow(path, withItself = true)
        Paths.parent(path)?.let(::invalidate)
    }

    /** The path of the known folder with [documentId], for the provider's change notices. */
    @Synchronized
    fun folderOf(documentId: String): String? =
        entries.entries.firstOrNull { it.value.document.documentId == documentId && it.value.document.isDirectory }?.key

    private fun isFresh(listing: Listing): Boolean = !listing.isStale && clock() - listing.at < freshMillis

    private fun removeBelow(path: String, withItself: Boolean) {
        val below = { key: String -> key.startsWith("$path/") || (withItself && key == path) }
        entries.keys.removeAll(below)
        listings.keys.removeAll(below)
    }

    private companion object {
        const val FRESH_MILLIS = 3000L
    }
}
