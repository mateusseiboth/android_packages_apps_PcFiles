package org.lineageos.pcfiles

import android.app.Activity
import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.lineageos.pcfiles.core.ExternalStorageDocs
import org.lineageos.pcfiles.core.FolderTab
import org.lineageos.pcfiles.core.Location
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.folderPath
import org.lineageos.pcfiles.core.StorageRoots
import org.lineageos.pcfiles.core.TabSession
import org.lineageos.pcfiles.ui.FilesScreen
import org.lineageos.pcfiles.ui.FilesTheme

/**
 * A window (its own task): the launcher's and other apps' intents, and the system's "New window". Only the
 * first window of the process restores and saves the session; every window has its own tabs and view model.
 * Ctrl+N opens [NewWindowActivity], which keeps no session.
 */
open class MainActivity : ComponentActivity() {
    protected open val canOwnSession = true
    private var isMainWindow = false
    private lateinit var viewModel: FilesViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(this)[FilesViewModel::class.java]
        isMainWindow = claimSession()
        viewModel.isMainWindow = isMainWindow
        val locations = if (savedInstanceState == null) route(intent) else emptyList()
        val movedTab = if (savedInstanceState == null) readMovedTab(intent) else null
        viewModel.start(locations, restoreSession = isMainWindow, movedTab = movedTab)
        if (savedInstanceState == null) revealAsked(intent)
        if (savedInstanceState == null) askEmptyTrash(intent)
        setContent {
            FilesTheme {
                FilesScreen(viewModel)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isMainWindow) sessionOwner.compareAndSet(this, null)
    }

    /** True for the one window that keeps the saved tabs; the next window takes over when it closes. */
    private fun claimSession(): Boolean = canOwnSession && (sessionOwner.get() === this || sessionOwner.compareAndSet(null, this))

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        route(intent).forEach { viewModel.openTab(it) }
        revealAsked(intent)
        askEmptyTrash(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) viewModel.syncClipboard()
    }

    /** A tab moved here from another window (dragged off its bar), with its history. */
    private fun readMovedTab(intent: Intent): FolderTab? =
        intent.getStringExtra(EXTRA_TAB)?.let { TabSession.decodeTab(it, id = 0L) }

    /** The desktop's Trash menu: shows the trash and asks to empty it. */
    private fun askEmptyTrash(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_EMPTY_TRASH, false)) viewModel.requestEmptyTrash()
    }

    /** The item an intent asks to show selected: EXTRA_SELECT in EXTRA_PATH, or a file a URI names. */
    private fun revealAsked(intent: Intent) {
        val path = intent.getStringExtra(EXTRA_PATH)?.let { folder ->
            intent.getStringExtra(EXTRA_SELECT)?.let { name -> Paths.child(folder, name) }
        } ?: intent.data?.let(::pathOfContent)?.takeUnless { File(it).isDirectory }
        path?.let(viewModel::revealWhenShown)
    }

    private fun pathOfContent(uri: Uri): String? =
        ContentPaths.read(contentResolver, uri, services.rootPaths())

    override fun onResume() {
        super.onResume()
        viewModel.checkAccess()
    }

    /** The folders an intent asks for; folders of other document providers go on to DocumentsUI. */
    private fun route(intent: Intent): List<Location> {
        intent.getStringExtra(EXTRA_PATH)?.let { return listOf(Location.Folder(it)) }
        intent.getStringExtra(EXTRA_PLACE)?.let { return listOfNotNull(PLACES[it]) }
        if (intent.component?.className == TRASH_ALIAS) return listOf(Location.Trash)
        val routes: Map<String, (Intent) -> List<Location>> = mapOf(
            Intent.ACTION_VIEW to ::routeView,
            ACTION_VIEW_DOWNLOADS to { _ -> listOfNotNull(homeFolder("Download")) },
        )
        return routes[intent.action]?.invoke(intent).orEmpty()
    }

    private fun routeView(intent: Intent): List<Location> {
        val uri = intent.data ?: return emptyList()
        val roots = services.roots.value
        val primary = StorageRoots.primary(roots)?.path ?: return emptyList()
        val volumes = roots.mapNotNull { root -> root.uuid?.let { it to root.path } }.toMap()
        val path = ExternalStorageDocs.pathForFileUri(uri.toString())
            ?: ExternalStorageDocs.pathForUri(uri.authority, uri.pathSegments, primary, volumes)
            ?: pathOfContent(uri)
        if (path != null) return listOf(Location.Folder(folderOf(path)))
        forwardToDocumentsUi(intent)
        return emptyList()
    }

    private fun folderOf(path: String): String = path.takeIf { File(it).isDirectory } ?: File(path).parent ?: path

    private fun homeFolder(name: String): Location? =
        StorageRoots.primary(services.roots.value)?.let { Location.Folder("${it.path}/$name") }

    private fun forwardToDocumentsUi(intent: Intent) {
        try {
            startActivity(Intent(intent).setPackage(DOCUMENTS_UI).setComponent(null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            return
        }
        if (viewModel.tabs.tabs.isEmpty()) finish()
    }

    companion object {
        private val sessionOwner = AtomicReference<MainActivity?>()

        const val EXTRA_PATH = "org.lineageos.pcfiles.extra.PATH"
        /** With [EXTRA_PATH]: the name of the item to select there (the desktop's "Show in Files"). */
        const val EXTRA_SELECT = "org.lineageos.pcfiles.extra.SELECT"
        /** For a place that is not a folder: [PLACES]' "recent" or "trash" (a tab moved to a new window). */
        const val EXTRA_PLACE = "org.lineageos.pcfiles.extra.PLACE"
        /** With the Trash entry point: asks to empty the trash (the desktop's Trash menu). */
        const val EXTRA_EMPTY_TRASH = "org.lineageos.pcfiles.extra.EMPTY_TRASH"
        /** A tab moved to a new window, with its history ([TabSession.encodeTab]). */
        private const val EXTRA_TAB = "org.lineageos.pcfiles.extra.TAB"
        /** The launcher entry of the desktop's Trash icon (an alias of this activity, see the manifest). */
        private const val TRASH_ALIAS = "org.lineageos.pcfiles.TrashActivity"
        private val PLACES: Map<String, Location> = mapOf("recent" to Location.Recent, "trash" to Location.Trash)
        private val PLACE_NAMES: Map<Location, String> = PLACES.entries.associate { (name, place) -> place to name }
        private const val ACTION_VIEW_DOWNLOADS = "android.intent.action.VIEW_DOWNLOADS"
        private const val DOCUMENTS_UI = "com.android.documentsui"

        fun openWindow(activity: Activity, location: Location?) {
            val intent = Intent(activity, NewWindowActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
            location?.folderPath?.let { intent.putExtra(EXTRA_PATH, it) }
            location?.let { PLACE_NAMES[it] }?.let { intent.putExtra(EXTRA_PLACE, it) }
            activity.startActivity(intent)
        }

        /** A window for [tab] (moved out of another window, with its history), at [bounds] (screen pixels) when given. */
        fun openWindow(activity: Activity, tab: FolderTab, bounds: Rect?) {
            val intent = Intent(activity, NewWindowActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_TAB, TabSession.encodeTab(tab))
            val options = bounds?.let { ActivityOptions.makeBasic().setLaunchBounds(it).toBundle() }
            activity.startActivity(intent, options)
        }
    }

    // These activities declare uiMode in configChanges, so a theme switch does not recreate them and the
    // caption the shell draws (it reads the window's light/dark system bars appearance, set once from
    // the theme at creation) would keep the old color. Update it by hand on a live switch.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isNight = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val light = WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (isNight) 0 else light, light)
    }
}

/** Ctrl+N window: same app, its own tabs, no saved session. */
class NewWindowActivity : MainActivity() {
    override val canOwnSession = false
}
