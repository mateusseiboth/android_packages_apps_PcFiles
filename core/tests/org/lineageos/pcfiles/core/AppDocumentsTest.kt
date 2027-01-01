package org.lineageos.pcfiles.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DRIVE = "com.google.android.apps.docs.storage"
private const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
private const val GOOGLE_DOC = "application/vnd.google-apps.document"

private fun root(title: String, summary: String = "", rootId: String = title, authority: String = DRIVE) =
    ProviderRoot(authority, rootId, "doc-$rootId", title, summary, packageName = "com.google.android.apps.docs")

private fun file(id: String, name: String, mime: String = "text/plain") = ProviderDocument(id, name, mime, size = 10, modified = 1000)

private fun folder(id: String, name: String) = ProviderDocument(id, name, ProviderDocument.DIRECTORY_MIME)

class ProviderRootsTest {
    @Test
    fun theSystemsOwnStorageProvidersAndThisAppAreShownNatively() {
        listOf(
            "com.android.externalstorage.documents",
            "com.android.providers.media.documents",
            "com.android.providers.downloads.documents",
            "com.android.mtp.documents",
        ).forEach { assertTrue(it, ProviderRoots.isNative(it, "android", "org.lineageos.pcfiles")) }
        assertTrue(ProviderRoots.isNative("org.lineageos.pcfiles.cloud", "org.lineageos.pcfiles", "org.lineageos.pcfiles"))
        assertFalse(ProviderRoots.isNative(DRIVE, "com.google.android.apps.docs", "org.lineageos.pcfiles"))
    }

    @Test
    fun theSystemsDebuggingAndArchiveProvidersStayOut() {
        listOf("com.android.shell.documents", "com.android.traceur.documents", "com.android.documentsui.archives")
            .forEach { assertTrue(it, ProviderRoots.isNative(it, "android", "org.lineageos.pcfiles")) }
        assertFalse(ProviderRoots.isNative("com.termux.documents", "com.termux", "org.lineageos.pcfiles"))
    }

    @Test
    fun rootsWithoutADocumentOrMarkedAdvancedAreNotBrowsable() {
        val drive = root("Drive")
        val recentsOnly = drive.copy(rootId = "recent", documentId = null)
        val advanced = drive.copy(rootId = "adv", isAdvanced = true)
        assertEquals(listOf(drive), ProviderRoots.browsable(listOf(drive, recentsOnly, advanced)))
    }

    @Test
    fun hiddenRootsLeaveTheSidebar() {
        val drive = root("Drive")
        val termux = root("Termux", authority = "com.termux.documents")
        assertEquals(listOf(termux), ProviderRoots.visible(listOf(drive, termux), setOf(drive.key)))
    }

    @Test
    fun aFolderIsNamedAfterTheTitleAndTheSummaryOnlyWhenTitlesRepeat() {
        val personal = root("Google Drive", "me@example.org", rootId = "a")
        val work = root("Google Drive", "me@work.example", rootId = "b")
        val termux = root("Termux", "~", rootId = "t", authority = "com.termux.documents")
        val names = ProviderRoots.mountNames(listOf(personal, work, termux), taken = emptySet())
        assertEquals("Google Drive (me@example.org)", names[personal.key])
        assertEquals("Google Drive (me@work.example)", names[work.key])
        assertEquals("Termux", names[termux.key])
    }

    @Test
    fun aNameTakenByAShareOrAnotherRootGetsANumber() {
        val dropbox = root("Dropbox", rootId = "x", authority = "com.dropbox.android.Dropbox.Documents")
        val sameTitle = root("Dropbox", rootId = "y", authority = "com.dropbox.android.Dropbox.Documents")
        val names = ProviderRoots.mountNames(listOf(dropbox, sameTitle), taken = setOf("dropbox"))
        assertEquals("Dropbox 2", names[dropbox.key])
        assertEquals("Dropbox 3", names[sameTitle.key])
    }

    @Test
    fun aSlashInATitleDoesNotMakeASubfolder() {
        val odd = root("A/B", rootId = "o")
        assertEquals("A_B", ProviderRoots.mountNames(listOf(odd), emptySet())[odd.key])
    }

    @Test
    fun anEmptyTitleFallsBackToTheRootId() {
        val blank = root(" ", rootId = "primary")
        assertEquals("primary", ProviderRoots.mountNames(listOf(blank), emptySet())[blank.key])
    }
}

class HiddenRootsTest {
    @Test
    fun hiddenKeysSurviveTheirOddCharacters() {
        val keys = setOf("com.example.docs/root one", "x/y\tz")
        assertEquals(keys, HiddenRoots.parse(HiddenRoots.encode(keys)))
        assertEquals(emptySet<String>(), HiddenRoots.parse(""))
    }
}

class DocumentNamesTest {
    @Test
    fun namesAFolderCannotHoldAreReplaced() {
        assertEquals("a_b", DocumentNames.sanitize("a/b"))
        assertEquals("a_b", DocumentNames.sanitize("a\u0000b"))
        assertEquals("_", DocumentNames.sanitize("."))
        assertEquals("_", DocumentNames.sanitize(".."))
        assertEquals("_", DocumentNames.sanitize(""))
        val long = DocumentNames.sanitize("é".repeat(200))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(long.all { it == 'é' })
    }

    @Test
    fun twoDocumentsWithOneNameBothShowUp() {
        val named = DocumentNames.assign(listOf(file("1", "notes.txt"), file("2", "notes.txt"), file("3", "Notes.txt")))
        assertEquals(listOf("notes.txt", "notes (2).txt", "Notes.txt"), named.map { it.name })
        assertEquals(listOf("1", "2", "3"), named.map { it.document.documentId })
    }

    @Test
    fun aVirtualDocumentShowsAsItsExportWithTheExtension() {
        val doc = ProviderDocument("g", "Report", GOOGLE_DOC, isVirtual = true, exportMime = DOCX)
        assertEquals("Report.docx", DocumentNames.assign(listOf(doc)).single().name)
    }

    @Test
    fun aVirtualDocumentWithNothingToExportIsLeftOut() {
        val doc = ProviderDocument("g", "Form", "application/vnd.google-apps.form", isVirtual = true, exportMime = null)
        assertTrue(DocumentNames.assign(listOf(doc)).isEmpty())
    }

    @Test
    fun renamingAVirtualDocumentDropsTheExtensionItWasShownWith() {
        val doc = ProviderDocument("g", "Report", GOOGLE_DOC, isVirtual = true, exportMime = DOCX)
        assertEquals("Budget", DocumentNames.displayNameFor("Budget.docx", doc))
        assertEquals("Budget.txt", DocumentNames.displayNameFor("Budget.txt", doc))
        assertEquals("b.docx", DocumentNames.displayNameFor("b.docx", file("1", "a.docx", DOCX)))
    }
}

class ExportTypesTest {
    @Test
    fun officeFormatsComeBeforePdf() {
        assertEquals(DOCX, ExportTypes.choose(listOf("application/pdf", DOCX, "text/plain")))
        assertEquals("application/pdf", ExportTypes.choose(listOf("text/html", "application/pdf")))
    }

    @Test
    fun anyOfferedTypeIsBetterThanNone() {
        assertEquals("application/x-odd", ExportTypes.choose(listOf("application/x-odd")))
        assertNull(ExportTypes.choose(emptyList()))
    }

    @Test
    fun theExtensionFollowsTheType() {
        assertEquals("docx", ExportTypes.extensionOf(DOCX))
        assertEquals("pdf", ExportTypes.extensionOf("application/pdf"))
        assertEquals("jpg", ExportTypes.extensionOf("image/jpeg"))
        assertNull(ExportTypes.extensionOf("application/x-odd"))
    }
}

class DocumentTreeTest {
    private var now = 0L
    private val rootDocument = folder("root", "")

    private fun tree() = DocumentTree(rootDocument, { now }, freshMillis = 1000)

    @Test
    fun aListingNamesItsChildrenAndStaysFreshForAWhile() {
        val tree = tree()
        tree.record("/", listOf(folder("f", "Photos"), file("1", "a.txt")))
        assertEquals("f", tree.idOf("/Photos"))
        assertEquals(listOf("Photos", "a.txt"), tree.listing("/")?.map { it.name })
        assertTrue(tree.isFresh("/a.txt"))
        now = 1500
        assertNull(tree.listing("/"))
        assertFalse(tree.isFresh("/a.txt"))
        assertEquals("1", tree.idOf("/a.txt"))
    }

    @Test
    fun theRootIsAlwaysKnown() {
        val tree = tree()
        assertEquals("root", tree.idOf("/"))
        assertTrue(tree.isFresh("/"))
        assertEquals(rootDocument, tree.entry("/")?.document)
    }

    @Test
    fun aChildThatWentAwayTakesWhatWasBelowItAlong() {
        val tree = tree()
        tree.record("/", listOf(folder("f", "Photos")))
        tree.record("/Photos", listOf(file("p", "cat.jpg", "image/jpeg")))
        tree.record("/", listOf(file("1", "a.txt")))
        assertNull(tree.entry("/Photos"))
        assertNull(tree.entry("/Photos/cat.jpg"))
        assertNull(tree.listing("/Photos"))
    }

    @Test
    fun invalidatingKeepsTheIdsButNotTheListing() {
        val tree = tree()
        tree.record("/", listOf(file("1", "a.txt")))
        tree.invalidate("/")
        assertNull(tree.listing("/"))
        assertFalse(tree.isFresh("/a.txt"))
        assertEquals("1", tree.idOf("/a.txt"))
    }

    @Test
    fun forgettingAPathDropsItAndMarksItsFolderStale() {
        val tree = tree()
        tree.record("/", listOf(folder("f", "Photos")))
        tree.record("/Photos", listOf(file("p", "cat.jpg", "image/jpeg")))
        tree.forget("/Photos")
        assertNull(tree.idOf("/Photos"))
        assertNull(tree.idOf("/Photos/cat.jpg"))
        assertNull(tree.listing("/"))
    }

    @Test
    fun aNewItemIsKnownAtOnce() {
        val tree = tree()
        tree.record("/", listOf(file("1", "a.txt")))
        tree.put("/b.txt", file("2", "b.txt"))
        assertEquals("2", tree.idOf("/b.txt"))
        assertTrue(tree.isFresh("/b.txt"))
        assertEquals(listOf("a.txt", "b.txt"), tree.listing("/")?.map { it.name })
    }

    @Test
    fun aFolderWhoseIdChangedForgetsWhatWasBelowIt() {
        val tree = tree()
        tree.record("/", listOf(folder("f", "Photos")))
        tree.record("/Photos", listOf(file("p", "cat.jpg", "image/jpeg")))
        tree.record("/", listOf(folder("g", "Photos")))
        assertEquals("g", tree.idOf("/Photos"))
        assertNull(tree.entry("/Photos/cat.jpg"))
    }

    @Test
    fun theFolderOfADocumentIdIsFoundForChangeNotices() {
        val tree = tree()
        tree.record("/", listOf(folder("f", "Photos")))
        assertEquals("/Photos", tree.folderOf("f"))
        assertEquals("/", tree.folderOf("root"))
        assertNull(tree.folderOf("nope"))
    }
}
