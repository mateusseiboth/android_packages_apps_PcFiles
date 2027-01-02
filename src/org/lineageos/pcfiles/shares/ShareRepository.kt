package org.lineageos.pcfiles.shares

import android.content.Context
import android.provider.DocumentsContract
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.lineageos.pcfiles.cloud.CloudDocumentsProvider
import org.lineageos.pcfiles.core.CertificatePins
import org.lineageos.pcfiles.core.ServerCertificate
import org.lineageos.pcfiles.core.ShareConnection
import org.lineageos.pcfiles.core.ShareStorage

/**
 * The saved connections (preferences, no passwords), their encrypted passwords, the host keys of SFTP servers and the
 * TLS certificates the person trusted for WebDAV and Nextcloud servers.
 */
class ShareRepository(val context: Context) {
    private val prefs = context.getSharedPreferences("shares", Context.MODE_PRIVATE)
    private val vault = ShareVault(prefs)

    private val _connections = MutableStateFlow(ShareStorage.parse(prefs.getString(KEY_CONNECTIONS, "").orEmpty()))
    val connections: StateFlow<List<ShareConnection>> = _connections.asStateFlow()

    fun newId(): String = UUID.randomUUID().toString()

    /**
     * Adds or replaces a connection; a null [password] keeps the saved one. Saving trusts the server's key again.
     * Trusted certificates stay for the same server unless [forgetCertificates].
     */
    fun save(connection: ShareConnection, password: String?, forgetCertificates: Boolean = false) {
        val before = _connections.value.firstOrNull { it.id == connection.id }
        forgetHostKey(connection.id)
        val pins = certificatePins(connection.id).onlyHost(connection.host).takeUnless { forgetCertificates } ?: CertificatePins.EMPTY
        writePins(connection.id, pins)
        _connections.update { list -> if (before == null) list + connection else list.map { if (it.id == connection.id) connection else it } }
        write()
        if (password != null) seal(connection.id, password)
    }

    fun remove(id: String) {
        _connections.update { list -> list.filterNot { it.id == id } }
        write()
        vault.remove(id)
        forgetHostKey(id)
        writePins(id, CertificatePins.EMPTY)
    }

    fun password(id: String): String = vault.open(id)

    fun hasPassword(id: String): Boolean = vault.has(id)

    private fun seal(id: String, password: String) = if (password.isEmpty()) vault.remove(id) else vault.seal(id, password)

    private fun write() {
        prefs.edit().putString(KEY_CONNECTIONS, ShareStorage.encode(_connections.value)).apply()
        // The file pickers list the cloud accounts: tell them the roots changed.
        context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(CloudDocumentsProvider.AUTHORITY), null)
    }

    /** The key (base64) an SFTP server showed the first time; later connections must show the same. */
    fun hostKey(id: String): String? = prefs.getString("hostkey.$id", null)

    fun saveHostKey(id: String, key: String) = prefs.edit().putString("hostkey.$id", key).apply()

    fun forgetHostKey(id: String) = prefs.edit().remove("hostkey.$id").apply()

    /** The certificates the person trusted for a connection, by server and port. */
    fun certificatePins(id: String): CertificatePins = CertificatePins.parse(prefs.getString("certificates.$id", null))

    /** Only after the person accepted [certificate]: from now on that server and port must show this one. */
    fun trustCertificate(id: String, certificate: ServerCertificate) = writePins(id, certificatePins(id).with(certificate))

    /** No pins removes the entry (a null value is a remove for SharedPreferences). */
    private fun writePins(id: String, pins: CertificatePins) = prefs.edit().putString("certificates.$id", pins.encode().ifEmpty { null }).apply()

    private companion object {
        const val KEY_CONNECTIONS = "connections"
    }
}
