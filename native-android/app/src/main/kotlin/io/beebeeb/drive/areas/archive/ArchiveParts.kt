package io.beebeeb.drive.areas.archive

import io.beebeeb.drive.core.ArchiveEntry
import io.beebeeb.kit.AkIcon

/** A folder or file inside an archive, with the folders the entries' paths imply (DA-1515). */
internal data class ArchiveNode(
    val name: String,
    val path: String,
    val isFolder: Boolean,
    val size: Long = 0,
    val encrypted: Boolean = false,
    val refused: String? = null,
    val children: List<ArchiveNode> = emptyList(),
) {
    /** Folder rows say how many items are in them. */
    val itemCount: Int get() = children.size
}

/**
 * An archive's flat list of paths as a tree of folders and files: folders first, then each list
 * by name. Nothing is unpacked; the paths and sizes come from the archive's own table.
 */
internal class ArchiveTree(entries: List<ArchiveEntry>) {
    private val root = Branch("", "")

    init {
        for (entry in entries) add(entry)
    }

    fun children(at: String): List<ArchiveNode> {
        val clean = clean(at)
        if (clean.isEmpty()) return root.toNode().children
        var current = root
        for (part in clean.split('/')) {
            current = current.kids[part] ?: return emptyList()
        }
        return current.toNode().children
    }

    /** The folder above [at], or "" at the top. */
    fun parent(at: String): String = clean(at).substringBeforeLast('/', "")

    private fun add(entry: ArchiveEntry) {
        val path = clean(entry.path)
        if (path.isEmpty()) return
        val parts = path.split('/')
        var current = root
        var acc = ""
        parts.forEachIndexed { index, part ->
            acc = if (acc.isEmpty()) part else "$acc/$part"
            val next = current.kids.getOrPut(part) { Branch(part, acc) }
            if (index == parts.lastIndex) {
                next.folder = entry.isFolder
                next.size = entry.size
                next.encrypted = entry.encrypted
                next.refused = entry.refused
            } else {
                next.folder = true
            }
            current = next
        }
    }

    private fun clean(path: String): String =
        path.split('/').filter { it.isNotEmpty() }.joinToString("/")

    private class Branch(val name: String, val path: String) {
        val kids = LinkedHashMap<String, Branch>()
        var folder = true
        var size = 0L
        var encrypted = false
        var refused: String? = null

        fun toNode(): ArchiveNode = ArchiveNode(
            name = name,
            path = path,
            isFolder = folder,
            size = size,
            encrypted = encrypted,
            refused = refused,
            children = kids.values
                .map { it.toNode() }
                .sortedWith(compareBy({ !it.isFolder }, { it.name.lowercase() })),
        )
    }
}

/** The tile an entry wears: a photo for pictures, a document for everything else. */
internal fun archiveIcon(name: String): AkIcon {
    val ext = name.substringAfterLast('.', "").lowercase()
    return if (ext in PHOTO_EXTS) AkIcon.Photo else AkIcon.Doc
}

private val PHOTO_EXTS = setOf(
    "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff",
    "dng", "raw", "cr2", "cr3", "nef", "arw", "sr2", "raf", "orf", "rw2", "svg",
)
