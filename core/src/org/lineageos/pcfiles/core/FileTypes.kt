package org.lineageos.pcfiles.core

import java.util.Locale

/** What the icon and the "Type" column show. [hasThumbnail]: the grid draws a preview of the content. */
enum class FileKind(val hasThumbnail: Boolean) {
    FOLDER(false),
    IMAGE(true),
    VIDEO(true),
    AUDIO(true),
    PDF(true),
    DOCUMENT(false),
    SPREADSHEET(false),
    PRESENTATION(false),
    TEXT(false),
    CODE(false),
    ARCHIVE(false),
    APK(true),
    OTHER(false),
}

object FileTypes {
    const val DIRECTORY_MIME = "inode/directory"
    const val UNKNOWN_MIME = "application/octet-stream"

    private val MIME_BY_EXTENSION = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
        "webp" to "image/webp", "bmp" to "image/bmp", "heic" to "image/heic", "heif" to "image/heif",
        "avif" to "image/avif", "svg" to "image/svg+xml", "ico" to "image/x-icon", "tif" to "image/tiff",
        "tiff" to "image/tiff", "dng" to "image/x-adobe-dng",
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "avi" to "video/x-msvideo", "mov" to "video/quicktime", "3gp" to "video/3gpp", "ts" to "video/mp2t",
        "wmv" to "video/x-ms-wmv", "mpg" to "video/mpeg", "mpeg" to "video/mpeg",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "flac" to "audio/flac",
        "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/opus", "wav" to "audio/x-wav",
        "wma" to "audio/x-ms-wma", "mid" to "audio/midi", "midi" to "audio/midi", "amr" to "audio/amr",
        "pdf" to "application/pdf",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "odt" to "application/vnd.oasis.opendocument.text", "rtf" to "application/rtf",
        "epub" to "application/epub+zip",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet", "csv" to "text/csv",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        "txt" to "text/plain", "log" to "text/plain", "md" to "text/markdown", "ini" to "text/plain",
        "conf" to "text/plain", "srt" to "application/x-subrip",
        "html" to "text/html", "htm" to "text/html", "css" to "text/css", "js" to "application/javascript",
        "json" to "application/json", "xml" to "text/xml", "yaml" to "text/x-yaml", "yml" to "text/x-yaml",
        "kt" to "text/x-kotlin", "kts" to "text/x-kotlin", "java" to "text/x-java", "c" to "text/x-csrc",
        "h" to "text/x-chdr", "cpp" to "text/x-c++src", "cc" to "text/x-c++src", "hpp" to "text/x-c++hdr",
        "py" to "text/x-python", "sh" to "application/x-sh", "rs" to "text/x-rust", "go" to "text/x-go",
        "rb" to "text/x-ruby", "php" to "application/x-php", "sql" to "application/sql",
        "toml" to "text/plain", "gradle" to "text/plain", "bp" to "text/plain", "mk" to "text/plain",
        "zip" to "application/zip", "jar" to "application/java-archive", "rar" to "application/x-rar-compressed",
        "7z" to "application/x-7z-compressed", "tar" to "application/x-tar", "gz" to "application/gzip",
        "tgz" to "application/gzip", "bz2" to "application/x-bzip2", "xz" to "application/x-xz",
        "zst" to "application/zstd", "iso" to "application/x-iso9660-image",
        "apk" to "application/vnd.android.package-archive",
        "ttf" to "font/ttf", "otf" to "font/otf", "woff" to "font/woff", "woff2" to "font/woff2",
    )

    private val CODE_EXTENSIONS = setOf(
        "html", "htm", "css", "js", "json", "xml", "yaml", "yml", "kt", "kts", "java", "c", "h", "cpp", "cc",
        "hpp", "py", "sh", "rs", "go", "rb", "php", "sql", "toml", "gradle", "bp", "mk",
    )

    private val KIND_BY_MIME = mapOf(
        "application/pdf" to FileKind.PDF,
        "application/msword" to FileKind.DOCUMENT,
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to FileKind.DOCUMENT,
        "application/vnd.oasis.opendocument.text" to FileKind.DOCUMENT,
        "application/rtf" to FileKind.DOCUMENT,
        "application/epub+zip" to FileKind.DOCUMENT,
        "application/vnd.ms-excel" to FileKind.SPREADSHEET,
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to FileKind.SPREADSHEET,
        "application/vnd.oasis.opendocument.spreadsheet" to FileKind.SPREADSHEET,
        "text/csv" to FileKind.SPREADSHEET,
        "application/vnd.ms-powerpoint" to FileKind.PRESENTATION,
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to FileKind.PRESENTATION,
        "application/vnd.oasis.opendocument.presentation" to FileKind.PRESENTATION,
        "application/zip" to FileKind.ARCHIVE,
        "application/java-archive" to FileKind.ARCHIVE,
        "application/x-rar-compressed" to FileKind.ARCHIVE,
        "application/x-7z-compressed" to FileKind.ARCHIVE,
        "application/x-tar" to FileKind.ARCHIVE,
        "application/gzip" to FileKind.ARCHIVE,
        "application/x-bzip2" to FileKind.ARCHIVE,
        "application/x-xz" to FileKind.ARCHIVE,
        "application/zstd" to FileKind.ARCHIVE,
        "application/x-iso9660-image" to FileKind.ARCHIVE,
        "application/vnd.android.package-archive" to FileKind.APK,
        "application/x-subrip" to FileKind.TEXT,
    )

    private val KIND_BY_MIME_PREFIX = listOf(
        "image/" to FileKind.IMAGE,
        "video/" to FileKind.VIDEO,
        "audio/" to FileKind.AUDIO,
        "text/" to FileKind.TEXT,
    )

    private val EXTRACTABLE = setOf("zip")

    /** Images Android cannot decode into a bitmap, so the wallpaper cropper cannot take them. */
    private val NOT_DECODABLE_IMAGES = setOf("image/svg+xml", "image/tiff")

    fun extensionOf(name: String): String = Paths.splitExtension(name).second.lowercase(Locale.ROOT)

    /** The last part decides the type: "backup.tar.gz" is gzip. */
    private fun lastExtensionOf(name: String): String = extensionOf(name).substringAfterLast('.')

    fun mimeFor(name: String): String = MIME_BY_EXTENSION[lastExtensionOf(name)] ?: UNKNOWN_MIME

    fun kindFor(name: String, isDirectory: Boolean): FileKind {
        if (isDirectory) return FileKind.FOLDER
        if (lastExtensionOf(name) in CODE_EXTENSIONS) return FileKind.CODE
        return kindForMime(mimeFor(name))
    }

    fun kindForMime(mime: String): FileKind =
        KIND_BY_MIME[mime] ?: KIND_BY_MIME_PREFIX.firstOrNull { mime.startsWith(it.first) }?.second ?: FileKind.OTHER

    fun isExtractable(name: String): Boolean = lastExtensionOf(name) in EXTRACTABLE

    /** An image the system's wallpaper flow can show: a picture Android decodes (not SVG or TIFF). */
    fun isWallpaperImage(name: String): Boolean = mimeFor(name).let { kindForMime(it) == FileKind.IMAGE && it !in NOT_DECODABLE_IMAGES }
}
