package org.lineageos.pcfiles.shares

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.lineageos.pcfiles.core.FuseServer
import org.lineageos.pcfiles.core.LocalNetwork
import org.lineageos.pcfiles.core.PercentCoding
import org.lineageos.pcfiles.core.ShareConnection
import org.lineageos.pcfiles.core.ShareDaemon
import org.lineageos.pcfiles.core.ShareException
import org.lineageos.pcfiles.core.ShareFailure
import org.lineageos.pcfiles.core.ShareResult

/**
 * Connects and disconnects the saved shares. SMB and NFS are mounted by pc-sharesd (the kernel does the work);
 * for the others this app opens the server (SFTP, FTP, WebDAV), pc-sharesd mounts a FUSE file system and hands over
 * its descriptor, and a [FuseServer] answers the kernel from then on. Either way the share is the folder
 * ~/mnt/<name>, which every app and the Terminal see.
 */
class ShareManager(private val app: Application, private val onChanged: () -> Unit) {
    val repository = ShareRepository(app)

    /** Ids of the connections that are mounted now. */
    val mounted = MutableStateFlow<Set<String>>(emptySet())

    /** Ids being connected or disconnected. */
    val working = MutableStateFlow<Set<String>>(emptySet())

    /** How many shares this app serves itself; the foreground service lives while there are any. */
    val served = MutableStateFlow(0)

    private val hosts = ConcurrentHashMap<String, Thread>()

    /**
     * Who else serves FUSE folders in ~/mnt that are not saved connections (the open vaults, VaultManager; the
     * apps' document providers, AppProviders): [refresh] leaves their names mounted, and they count in [served] so
     * the service keeps them alive. A source lists a name before it asks pc-sharesd to mount it, so a refresh
     * running meanwhile does not unmount it.
     */
    private val servedSources = CopyOnWriteArrayList<() -> Set<String>>()

    fun addServed(source: () -> Set<String>) {
        servedSources += source
    }

    /** The ~/mnt names the other sources serve now. */
    fun otherServed(): Set<String> = servedSources.flatMap { it() }.toSet()

    private val mounters: Map<Boolean, (ShareConnection, String, String) -> ShareResult> = mapOf(
        true to ::mountByKernel,
        false to ::mountServed,
    )

    /** Blocks; run it off the main thread. */
    fun connect(connection: ShareConnection): ShareResult {
        if (connection.id in mounted.value) return ShareResult.Mounted
        return track(connection.id) {
            try {
                val server = InetAddress.getByName(connection.host.trim())
                if (isBlockedByLocalNetwork(connection, server)) return@track ShareResult.Failed(ShareFailure.LOCAL_NETWORK)
                val address = server.hostAddress.orEmpty().substringBefore('%')
                mounters.getValue(connection.protocol.isKernelMount)(connection, address, repository.password(connection.id))
            } catch (error: ShareException) {
                ShareResult.Failed(error.failure, error.certificate)
            } catch (_: IOException) {
                ShareResult.Failed(ShareFailure.UNREACHABLE)
            }
        }
    }

    /** Blocks. A share some app still uses is not unmounted: [ShareFailure.BUSY]. */
    fun disconnect(connection: ShareConnection): ShareResult = track(connection.id) {
        val answer = DaemonLink.ask(ShareDaemon.buildUnmount(connection)) ?: return@track ShareResult.Failed(ShareFailure.FAILED)
        ShareDaemon.parseReply(answer.result) ?: ShareResult.Failed(ShareFailure.FAILED)
    }

    /** Asks pc-sharesd what is mounted, and lets go of what this app no longer serves. */
    fun refresh() {
        val answer = DaemonLink.ask(ShareDaemon.buildList(), startIfNeeded = false)
        val names = answer?.let { ShareDaemon.parseList(it.lines) }.orEmpty()
        val connections = repository.connections.value
        mounted.value = connections.filter { it.mountName in names }.map { it.id }.toSet()
        val servedNames = connections.filter { hosts.containsKey(it.id) }.map { it.mountName }.toSet() + otherServed()
        names.filter { (name, kind) -> kind.startsWith("fuse") && name !in servedNames }.keys.forEach { name ->
            DaemonLink.ask("UNMOUNT name=${PercentCoding.encode(name)} force=1\n", startIfNeeded = false)
        }
        onChanged()
    }

    /** At login: the connections marked to connect by themselves. */
    fun connectAutomatic() = thread(isDaemon = true, name = "pcfiles-shares") {
        refresh()
        repository.connections.value.filter { it.autoConnect && it.id !in mounted.value }.forEach { connect(it) }
    }

    /**
     * SFTP, FTP and WebDAV connect from this app, so a server on the local network needs ACCESS_LOCAL_NETWORK
     * (held by default, the person may revoke it). Without it Android drops the packets and the connection would
     * only time out. SMB and NFS are mounted by pc-sharesd, which is not affected.
     */
    private fun isBlockedByLocalNetwork(connection: ShareConnection, server: InetAddress): Boolean =
        !connection.protocol.isKernelMount && LocalNetwork.isLocal(server) &&
            app.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

    private fun mountByKernel(connection: ShareConnection, address: String, password: String): ShareResult {
        val answer = DaemonLink.ask(ShareDaemon.buildMount(connection, address, password)) ?: return ShareResult.Failed(ShareFailure.FAILED)
        return ShareDaemon.parseReply(answer.result) ?: ShareResult.Failed(ShareFailure.FAILED)
    }

    private fun mountServed(connection: ShareConnection, address: String, password: String): ShareResult {
        val store = ShareStores.open(connection, password, repository)
        val answer = DaemonLink.ask(ShareDaemon.buildMount(connection, address, ""))
        val result = answer?.let { ShareDaemon.parseReply(it.result) }
        val descriptor = answer?.descriptor
        if (result != ShareResult.Mounted || descriptor == null) {
            store.close()
            return result as? ShareResult.Failed ?: ShareResult.Failed(ShareFailure.FAILED)
        }
        val server = FuseServer(
            store, FileInputStream(descriptor), FileOutputStream(descriptor), File(app.cacheDir, "spool/${connection.id}"),
        ) { onServerEnded(connection.id) }
        hosts[connection.id] = thread(isDaemon = true, name = "pcfiles-share-${connection.mountName}") { server.run() }
        updateServed()
        return ShareResult.Mounted
    }

    private fun onServerEnded(id: String) {
        hosts.remove(id)
        updateServed()
        refresh()
    }

    /** After a share or a vault starts or stops being served: the service runs while anything is. */
    fun updateServed() {
        served.value = hosts.size + otherServed().size
        if (served.value > 0) ShareService.start(app)
    }

    private fun track(id: String, action: () -> ShareResult): ShareResult {
        working.update { it + id }
        try {
            return action()
        } finally {
            working.update { it - id }
            refresh()
        }
    }
}
