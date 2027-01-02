package org.lineageos.pcfiles.shares

import org.lineageos.pcfiles.core.CertificatePins
import org.lineageos.pcfiles.core.NextcloudPaths
import org.lineageos.pcfiles.core.ShareConnection
import org.lineageos.pcfiles.core.ShareStore

/**
 * A Nextcloud or ownCloud account is WebDAV at <site folder>/remote.php/dav/files/<user id>: the same store as any
 * WebDAV server. The server names the user id first (it may differ from the login, an e-mail address or the login
 * flow's name); the typed user is used when it does not say.
 */
object NextcloudStore {
    fun open(connection: ShareConnection, password: String, pins: CertificatePins): ShareStore {
        val link = WebDavStore.linkFor(connection.copy(isGuest = false), password, pins)
        val principal = WebDavStore.findPrincipal(link, NextcloudPaths.davRoot(connection.domain))
        val user = principal?.let(NextcloudPaths::userIdOf) ?: connection.user
        return WebDavStore.openOn(link, NextcloudPaths.davPath(connection.domain, user, connection.path))
    }
}
