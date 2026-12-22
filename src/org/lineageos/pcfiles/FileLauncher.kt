package org.lineageos.pcfiles

import android.app.Activity
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.Log
import org.lineageos.pcfiles.core.FileEntry

/** An app that opens a file type; [linuxApp] names a Linux app of PcWayland, which [component] opens. */
data class AppChoice(val label: String, val icon: Drawable, val component: ComponentName, val linuxApp: String? = null) {
    val key: String get() = component.flattenToString() + linuxApp.orEmpty()
}

/** Opening, "Open with" and sharing, through content URIs of [FileShareProvider]. */
class FileLauncher(private val context: Context) {
    private val packages = context.packageManager

    fun viewIntent(entry: FileEntry): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileShareProvider.uriFor(entry.path), entry.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    /** The apps that open [entry], the default one first, then each Linux app that opens it. */
    fun apps(entry: FileEntry): List<AppChoice> {
        val default = defaultApp(entry)?.component
        val linuxApps = linuxApps(entry)
        // With the Linux apps listed one by one, PcWayland's own "Linux app" entry would only repeat them.
        val hidden = setOfNotNull(context.packageName, LINUX_PACKAGE.takeIf { linuxApps.isNotEmpty() })
        return packages.queryIntentActivities(viewIntent(entry), PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.packageName !in hidden }
            .map { info ->
                AppChoice(
                    info.loadLabel(packages).toString(),
                    info.loadIcon(packages),
                    ComponentName(info.activityInfo.packageName, info.activityInfo.name),
                )
            }
            .distinctBy { it.component }
            .sortedWith(compareBy<AppChoice> { it.component != default }.thenBy { it.label.lowercase() }) + linuxApps
    }

    /**
     * The Linux apps that open [entry]'s type, best first, from PcWayland (README, "Open with"); none when it
     * is not there. Each opens through PcWayland's OpenWithActivity, which hands the file to its container.
     */
    private fun linuxApps(entry: FileEntry): List<AppChoice> = runCatching {
        val uri = Uri.Builder().scheme("content").authority(LINUX_APPS).appendPath("handlers").appendQueryParameter("type", entry.mime).build()
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            generateSequence { cursor.takeIf { it.moveToNext() } }
                .map { linuxChoice(it.getString(0), it.getString(1), it.getString(2)) }
                .toList()
        }.orEmpty()
    }.onFailure { Log.w(TAG, "Linux apps: ${it.message}") }.getOrDefault(emptyList())

    private fun linuxChoice(id: String, label: String, container: String): AppChoice {
        val iconUri = Uri.Builder().scheme("content").authority(LINUX_APPS).appendPath("icon").appendPath(id).build()
        val icon = runCatching { context.contentResolver.openInputStream(iconUri)?.use { BitmapDrawable(context.resources, it) } }.getOrNull()
            ?: packages.getApplicationIcon(LINUX_PACKAGE)
        return AppChoice(context.getString(R.string.open_with_linux_app, label, container), icon, ComponentName(LINUX_PACKAGE, LINUX_OPEN_WITH), id)
    }

    /** The app chosen as default for the type, or null when Android would ask. */
    fun defaultApp(entry: FileEntry): AppChoice? {
        val info = packages.resolveActivity(viewIntent(entry), PackageManager.MATCH_DEFAULT_ONLY) ?: return null
        val activity = info.activityInfo
        if (activity.packageName == ANDROID_PACKAGE || activity.packageName == context.packageName) return null
        return AppChoice(info.loadLabel(packages).toString(), info.loadIcon(packages), ComponentName(activity.packageName, activity.name))
    }

    /** False when no app opens it. [linuxApp]: the Linux app PcWayland opens it with. */
    fun open(activity: Activity, entry: FileEntry, component: ComponentName? = null, linuxApp: String? = null): Boolean = try {
        activity.startActivity(viewIntent(entry).apply {
            component?.let(::setComponent)
            linuxApp?.let { putExtra(EXTRA_LINUX_APP, it) }
        })
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /**
     * The system's wallpaper flow for the image [entry]: the preview of Wallpaper & style, where the person picks
     * the home screen, the lock screen or both; without it, the apps that take ACTION_ATTACH_DATA ([title] heads
     * that list). False when none opened.
     */
    fun setAsWallpaper(activity: Activity, entry: FileEntry, title: String): Boolean = try {
        activity.startActivity(wallpaperIntent(entry, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    // WallpaperManager names the cropper of the launcher or of config_wallpaperCropperPackage, and throws when
    // there is none.
    private fun wallpaperIntent(entry: FileEntry, title: String): Intent {
        val uri = FileShareProvider.uriFor(entry.path)
        return runCatching { WallpaperManager.getInstance(context).getCropAndSetWallpaperIntent(uri) }.getOrNull()
            ?: Intent.createChooser(
                Intent(Intent.ACTION_ATTACH_DATA)
                    .setDataAndType(uri, entry.mime)
                    .putExtra(EXTRA_MIME_TYPE, entry.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                title,
            )
    }

    fun share(activity: Activity, entries: List<FileEntry>, title: String) {
        val uris = entries.map { FileShareProvider.uriFor(it.path) }
        val type = entries.map { it.mime }.distinct().singleOrNull() ?: "*/*"
        val clip = ClipData.newRawUri(null, uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        send.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = clip
        activity.startActivity(Intent.createChooser(send, title))
    }

    private companion object {
        const val TAG = "PcFiles"
        const val ANDROID_PACKAGE = "android"

        /** The type of an ACTION_ATTACH_DATA image, which galleries read besides the intent's own. */
        const val EXTRA_MIME_TYPE = "mimeType"

        // PcWayland, the Linux apps (packages/apps/PcWayland: LinuxAppsProvider, OpenWithActivity).
        const val LINUX_PACKAGE = "org.lineageos.pcwayland"
        const val LINUX_APPS = "org.lineageos.pcwayland.apps"
        const val LINUX_OPEN_WITH = "org.lineageos.pcwayland.OpenWithActivity"
        const val EXTRA_LINUX_APP = "org.lineageos.pcwayland.extra.SHORTCUT"
    }
}
