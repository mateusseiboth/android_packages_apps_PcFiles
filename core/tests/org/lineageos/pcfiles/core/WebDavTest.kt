package org.lineageos.pcfiles.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextcloudPathsTest {
    @Test
    fun siteInASubfolderGoesBeforeRemotePhp() {
        val expected = "nextcloud/remote.php/dav/files/jane"
        listOf("nextcloud", "/nextcloud", "/nextcloud/", " nextcloud/ ").forEach { webRoot ->
            assertEquals(webRoot, expected, NextcloudPaths.davPath(webRoot, "jane", ""))
        }
    }

    @Test
    fun siteAtTheRootHasNoFolderBeforeRemotePhp() {
        assertEquals("remote.php/dav/files/jane", NextcloudPaths.davPath("", "jane", ""))
        assertEquals("remote.php/dav/files/jane", NextcloudPaths.davPath("/", "jane", "/"))
    }

    @Test
    fun folderToStartInGoesAfterTheUser() {
        assertEquals("nextcloud/remote.php/dav/files/jane/Photos/2026", NextcloudPaths.davPath("nextcloud", "jane", "/Photos/2026/"))
    }

    @Test
    fun davRootIsWhereTheServerNamesTheSignedInUser() {
        assertEquals("/nextcloud/remote.php/dav/", NextcloudPaths.davRoot("nextcloud/"))
        assertEquals("/remote.php/dav/", NextcloudPaths.davRoot(""))
    }

    @Test
    fun userIdComesFromThePrincipalTheServerNames() {
        assertEquals("jane", NextcloudPaths.userIdOf("/nextcloud/remote.php/dav/principals/users/jane/"))
        assertEquals("jane@example.org", NextcloudPaths.userIdOf("/remote.php/dav/principals/users/jane%40example.org/"))
        assertEquals("Jane Doe", NextcloudPaths.userIdOf("https://10.0.0.5/nextcloud/remote.php/dav/principals/users/Jane%20Doe"))
    }

    @Test
    fun noUserIdWithoutAUserPrincipal() {
        assertNull(NextcloudPaths.userIdOf(""))
        assertNull(NextcloudPaths.userIdOf("/remote.php/dav/principals/groups/admin/"))
        assertNull(NextcloudPaths.userIdOf("/remote.php/dav/principals/users/"))
    }
}

class HttpSharesTest {
    private fun connection(protocol: ShareProtocol, port: Int = 0) = ShareConnection("id", protocol, "Nextcloud", "10.0.0.5", port)

    @Test
    fun secureKindsUseTls() {
        assertTrue(HttpShares.isSecure(connection(ShareProtocol.NEXTCLOUDS)))
        assertTrue(HttpShares.isSecure(connection(ShareProtocol.WEBDAVS)))
    }

    @Test
    fun port443UsesTlsEvenWithThePlainKind() {
        assertTrue(HttpShares.isSecure(connection(ShareProtocol.NEXTCLOUD, 443)))
        assertTrue(HttpShares.isSecure(connection(ShareProtocol.WEBDAV, 443)))
    }

    @Test
    fun plainKindsOnOtherPortsDoNot() {
        assertFalse(HttpShares.isSecure(connection(ShareProtocol.NEXTCLOUD)))
        assertFalse(HttpShares.isSecure(connection(ShareProtocol.WEBDAV, 8080)))
    }
}

class HttpRedirectsTest {
    private val plain = HttpTarget(isSecure = false, host = "10.0.0.5", port = 80, path = "/nextcloud/remote.php/dav/")

    @Test
    fun httpToHttpsOnTheSameHostIsFollowed() {
        val next = HttpRedirects.follow(plain, "https://10.0.0.5/nextcloud/remote.php/dav/")
        assertEquals(HttpTarget(isSecure = true, host = "10.0.0.5", port = 443, path = "/nextcloud/remote.php/dav/"), next)
    }

    @Test
    fun portAndQueryOfTheLocationAreKept() {
        val next = HttpRedirects.follow(plain, "https://10.0.0.5:8443/nextcloud/index.php?x=1")
        assertEquals(HttpTarget(isSecure = true, host = "10.0.0.5", port = 8443, path = "/nextcloud/index.php", query = "x=1"), next)
    }

    @Test
    fun relativeLocationStaysOnTheSameServer() {
        val next = HttpRedirects.follow(plain, "/nextcloud/remote.php/dav/files/jane/")
        assertEquals(plain.copy(path = "/nextcloud/remote.php/dav/files/jane/"), next)
    }

    @Test
    fun locationIsDecodedSoTheLinkEncodesItOnce() {
        val next = HttpRedirects.follow(plain, "/nextcloud/remote.php/dav/files/jane%40example.org/My%20Files/")
        assertEquals("/nextcloud/remote.php/dav/files/jane@example.org/My Files/", next?.path)
    }

    @Test
    fun hostNameCaseDoesNotMatter() {
        val named = plain.copy(host = "Cloud.Example.org")
        assertEquals(true, HttpRedirects.follow(named, "https://cloud.example.org/")?.isSecure)
    }

    @Test
    fun anotherHostIsNotFollowed() {
        assertNull(HttpRedirects.follow(plain, "https://cloud.example.org/nextcloud/"))
    }

    @Test
    fun httpsToHttpIsNotFollowed() {
        val secure = plain.copy(isSecure = true, port = 443)
        assertNull(HttpRedirects.follow(secure, "http://10.0.0.5/nextcloud/remote.php/dav/"))
    }

    @Test
    fun otherSchemesAndGarbageAreNotFollowed() {
        assertNull(HttpRedirects.follow(plain, "ftp://10.0.0.5/"))
        assertNull(HttpRedirects.follow(plain, "http://[bad"))
    }

    @Test
    fun onlyRedirectStatusesAreFollowed() {
        listOf(301, 302, 303, 307, 308).forEach { assertTrue("$it", HttpRedirects.isRedirect(it)) }
        listOf(200, 304, 401, 404).forEach { assertFalse("$it", HttpRedirects.isRedirect(it)) }
    }
}

class ShareCredentialsTest {
    @Test
    fun trailingNewlinesOfAPasteAreDropped() {
        assertEquals("s3cret", ShareCredentials.stripPastedNewlines("s3cret\n"))
        assertEquals("s3cret", ShareCredentials.stripPastedNewlines("s3cret\r\n"))
        assertEquals("s3cret", ShareCredentials.stripPastedNewlines("s3cret\n\n"))
    }

    @Test
    fun spacesAndEverythingElseStay() {
        assertEquals(" s3 cret ", ShareCredentials.stripPastedNewlines(" s3 cret "))
        assertEquals("\ts3cret\t", ShareCredentials.stripPastedNewlines("\ts3cret\t"))
        assertEquals("a\nb", ShareCredentials.stripPastedNewlines("a\nb"))
        assertEquals("pässwörd", ShareCredentials.stripPastedNewlines("pässwörd\n"))
    }
}
