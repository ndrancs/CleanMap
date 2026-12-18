package app.cleanmap

import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Files

data class FileItem(val path: String, val name: String, val size: Long, val modified: Long)
data class AppItem(
    val pkg: String, val label: String, val app: Long, val data: Long,
    val cache: Long, val lastUsed: Long, val system: Boolean
) { val total get() = app + data }   // Android already counts cache inside data

data class Scan(
    val total: Long = 0, val free: Long = 0,
    val files: List<FileItem> = emptyList(), val apps: List<AppItem> = emptyList(),
    val androidDirs: Long = 0
)

fun category(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg", "png", "webp", "heic", "gif", "dng" -> "Photos"
    "mp4", "mkv", "mov", "avi", "webm" -> "Videos"
    "mp3", "flac", "m4a", "ogg", "wav", "opus" -> "Audio"
    "apk", "apks", "xapk" -> "APK"
    "zip", "rar", "7z", "tar", "gz" -> "Archives"
    "iso", "obb", "pak", "bin", "dat", "big", "vpk", "wad", "nsp", "xci", "cso", "chd", "pkg" -> "Games & disk images"
    "pdf", "doc", "docx", "xls", "xlsx", "txt", "epub" -> "Documents"
    else -> "Other files"
}

object Scanner {
    fun files(onProgress: (Int, Long) -> Unit): List<FileItem> {
        val root = Environment.getExternalStorageDirectory().toPath()
        val skip = setOf("$root/Android/data", "$root/Android/obb", TRASH)
        val out = ArrayList<FileItem>()
        var bytes = 0L
        // walkFileTree reads each file's attributes once, much faster than File.walk
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) =
                if (dir.toString() in skip) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) {
                    out.add(FileItem(file.toString(), file.fileName.toString(), attrs.size(), attrs.lastModifiedTime().toMillis()))
                    bytes += attrs.size()
                    if (out.size % 500 == 0) onProgress(out.size, bytes)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
        onProgress(out.size, bytes)
        out.sortByDescending { it.size }
        return out
    }

    fun apps(ctx: Context, onProgress: (Int, Int) -> Unit): List<AppItem> {
        val pm = ctx.packageManager
        val stats = ctx.getSystemService(StorageStatsManager::class.java)
        val now = System.currentTimeMillis()
        val used = ctx.getSystemService(UsageStatsManager::class.java)
            .queryAndAggregateUsageStats(now - 365L * 86_400_000, now)
        val installed = pm.getInstalledApplications(0)
        return installed.mapIndexedNotNull { i, info ->
            onProgress(i + 1, installed.size)
            runCatching {
                val s = stats.queryStatsForPackage(StorageManager.UUID_DEFAULT, info.packageName, Process.myUserHandle())
                AppItem(
                    info.packageName, info.loadLabel(pm).toString(), s.appBytes, s.dataBytes, s.cacheBytes,
                    used[info.packageName]?.lastTimeUsed ?: 0L,
                    info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                )
            }.getOrNull()
        }.sortedByDescending { it.total }
    }

    fun space(): Pair<Long, Long> =
        StatFs(Environment.getDataDirectory().path).let { it.totalBytes to it.availableBytes }
}

/** Last results on disk, so the next launch shows something at once. */
object Cache {
    fun save(ctx: Context, files: List<FileItem>) = runCatching {
        File(ctx.cacheDir, "files.tsv").bufferedWriter().use { w ->
            files.forEach { if ('\n' !in it.path && '\t' !in it.path) w.appendLine("${it.size}\t${it.modified}\t${it.path}") }
        }
    }

    fun load(ctx: Context): List<FileItem> = runCatching {
        File(ctx.cacheDir, "files.tsv").readLines().map {
            val (size, time, path) = it.split('\t')
            FileItem(path, path.substringAfterLast('/'), size.toLong(), time.toLong())
        }
    }.getOrDefault(emptyList())
}

data class Progress(
    val files: Boolean = false, val fileCount: Int = 0, val fileBytes: Long = 0,
    val apps: Boolean = false, val appDone: Int = 0, val appAll: Int = 0,
    val android: Boolean = false
) {
    val running get() = files || apps || android
    fun short() = listOfNotNull(
        "Files: $fileCount".takeIf { files }, "Apps: $appDone of $appAll".takeIf { apps },
        "Game data".takeIf { android }
    ).joinToString(" · ", "⏳ Scanning ")
}
