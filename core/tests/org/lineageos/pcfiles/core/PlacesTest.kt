package org.lineageos.pcfiles.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val HOME = "/storage/emulated/10"
private val PRIMARY = StorageRoot(HOME, "Internal storage", isPrimary = true, isRemovable = false)
private val USB = StorageRoot("/storage/1A2B-3C4D", "SanDisk USB", isPrimary = false, isRemovable = true)

class PlacesTest {
    @Test
    fun standardPlacesFollowTheUserHome() {
        val places = Places.build(listOf(PRIMARY, USB), Bookmarks.EMPTY)
        val kinds = places.map { it.kind }
        assertEquals(
            listOf(
                PlaceKind.RECENT, PlaceKind.HOME, PlaceKind.DESKTOP, PlaceKind.DOCUMENTS, PlaceKind.DOWNLOADS,
                PlaceKind.PICTURES, PlaceKind.MUSIC, PlaceKind.VIDEOS, PlaceKind.TRASH, PlaceKind.VOLUME,
            ),
            kinds,
        )
        assertEquals(Location.Folder("$HOME/Download"), places.first { it.kind == PlaceKind.DOWNLOADS }.location)
        assertEquals(Location.Folder("$HOME/Movies"), places.first { it.kind == PlaceKind.VIDEOS }.location)
        assertEquals(Location.Recent, places.first().location)
        assertEquals(Location.Trash, places.first { it.kind == PlaceKind.TRASH }.location)
    }

    @Test
    fun volumesCarryTheirLabelAndBookmarksComeLast() {
        val bookmarks = Bookmarks.EMPTY.add("$HOME/Projects")
        val places = Places.build(listOf(PRIMARY, USB), bookmarks)
        val volume = places.first { it.kind == PlaceKind.VOLUME }
        assertEquals("SanDisk USB", volume.label)
        assertTrue(volume.isEjectable)
        assertEquals(PlaceKind.BOOKMARK, places.last().kind)
        assertEquals("Projects", places.last().label)
    }

    @Test
    fun appRootsComeAfterTheNetworkWithTheirTitle() {
        val drive = ProviderRoot("com.google.android.apps.docs.storage", "acc", "doc", "Google Drive", "me@example.org")
        val share = ShareConnection("s1", ShareProtocol.SFTP, "Server", "10.0.0.2")
        val places = Places.build(listOf(PRIMARY), Bookmarks.EMPTY, listOf(share), apps = listOf(AppPlace(drive, "$HOME/mnt/Google Drive")))
        val app = places.last()
        assertEquals(PlaceKind.APP, app.kind)
        assertEquals("Google Drive", app.label)
        assertEquals(drive, app.app)
        assertEquals(Location.Folder("$HOME/mnt/Google Drive"), app.location)
        assertEquals(PlaceKind.SHARE, places[places.size - 2].kind)
    }

    @Test
    fun withoutPrimaryVolumeThereIsNoHome() {
        val places = Places.build(listOf(USB), Bookmarks.EMPTY)
        assertFalse(places.any { it.kind == PlaceKind.HOME })
    }

    @Test
    fun rootForPicksTheLongestMatch() {
        val nested = StorageRoot("$HOME/mnt", "Nested", isPrimary = false, isRemovable = false)
        val roots = listOf(PRIMARY, USB, nested)
        assertEquals(nested, StorageRoots.rootFor("$HOME/mnt/a", roots))
        assertEquals(PRIMARY, StorageRoots.rootFor("$HOME/Download", roots))
        assertNull(StorageRoots.rootFor("/system", roots))
    }

    @Test
    fun upStopsAtStorageRoots() {
        val roots = listOf(PRIMARY, USB)
        assertEquals(Location.Folder(HOME), Navigation.parentOf(Location.Folder("$HOME/Download"), roots))
        assertNull(Navigation.parentOf(Location.Folder(HOME), roots))
        assertNull(Navigation.parentOf(Location.Folder(USB.path), roots))
        assertNull(Navigation.parentOf(Location.Trash, roots))
        assertEquals(Location.Folder("/system"), Navigation.parentOf(Location.Folder("/system/bin"), roots))
    }
}
