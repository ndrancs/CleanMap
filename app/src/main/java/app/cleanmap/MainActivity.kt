package app.cleanmap

import android.app.AppOpsManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {
    private var resumes by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Shizuku.addRequestPermissionResultListener(listener)
        setContent { CleanTheme { App(resumes) } }
    }

    private val listener = Shizuku.OnRequestPermissionResultListener { _, _ -> resumes++ }
    override fun onResume() { super.onResume(); resumes++ }
    override fun onDestroy() { Shizuku.removeRequestPermissionResultListener(listener); super.onDestroy() }
}

@Composable
fun App(resumes: Int) {
    val ctx = LocalContext.current
    val filesOk = remember(resumes) { Environment.isExternalStorageManager() }
    val usageOk = remember(resumes) {
        ctx.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName
        ) == AppOpsManager.MODE_ALLOWED
    }
    val shizuku = remember(resumes) { Shizu.state() }
    var scan by remember { mutableStateOf(Scan()) }
    var progress by remember { mutableStateOf(Progress()) }
    var working by remember { mutableStateOf(false) }
    var filesRound by remember { mutableIntStateOf(0) }
    var appsRound by remember { mutableIntStateOf(0) }

    LaunchedEffect(resumes) {
        val (total, free) = Scanner.space()
        scan = scan.copy(total = total, free = free)
    }
    LaunchedEffect(filesOk, filesRound) {
        if (!filesOk) return@LaunchedEffect
        if (scan.files.isEmpty()) {
            val old = withContext(Dispatchers.IO) { Cache.load(ctx) }
            scan = scan.copy(files = old)
        }
        progress = progress.copy(files = true)
        val files = withContext(Dispatchers.IO) {
            Scanner.files { count, bytes -> progress = progress.copy(fileCount = count, fileBytes = bytes) }
                .also { Cache.save(ctx, it) }
        }
        val (total, free) = Scanner.space()
        scan = scan.copy(total = total, free = free, files = files)
        progress = progress.copy(files = false)
    }
    LaunchedEffect(usageOk, appsRound) {
        if (!usageOk) return@LaunchedEffect
        progress = progress.copy(apps = true)
        val apps = withContext(Dispatchers.IO) {
            Scanner.apps(ctx) { done, all -> progress = progress.copy(appDone = done, appAll = all) }
        }
        scan = scan.copy(apps = apps)
        progress = progress.copy(apps = false)
    }
    LaunchedEffect(shizuku, filesRound) {
        if (shizuku != Shizu.State.READY) return@LaunchedEffect
        progress = progress.copy(android = true)
        val rows = withContext(Dispatchers.IO) { runCatching { Shizu.service()?.scanAndroidDirs() }.getOrNull() }
        if (rows != null) scan = scan.copy(androidDirs = rows.sumOf { it.split('|')[1].toLong() })
        progress = progress.copy(android = false)
    }
    // Coming back from a system page may mean an app was removed or cleared
    var leftForApp by remember { mutableStateOf(false) }
    LaunchedEffect(resumes) { if (leftForApp) { leftForApp = false; appsRound++ } }

    fun open(action: String, own: Boolean = true) {
        val uri = if (own) Uri.parse("package:${ctx.packageName}") else null
        ctx.startActivity(Intent(action).apply { data = uri })
    }

    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var trash by remember { mutableStateOf(emptyList<Trashed>()) }
    LaunchedEffect(filesOk, filesRound) { if (filesOk) trash = withContext(Dispatchers.IO) { Trash.list() } }

    fun toast(text: String) = Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
    fun work(block: suspend () -> Unit) {
        scope.launch {
            working = true
            runCatching { block() }.onFailure { toast("Failed: ${it.message}") }
            working = false
        }
    }
    fun shell(done: String, block: (IShellService) -> Boolean) = work {
        val ok = withContext(Dispatchers.IO) { Shizu.service()?.let(block) == true }
        toast(if (ok) done else "Failed. Check Shizuku")
        appsRound++
    }

    val actions = Actions(
        trash = { items ->
            work {
                val moved = withContext(Dispatchers.IO) { Trash.put(ctx, items) }
                val gone = moved.map { it.origin }
                scan = scan.copy(files = scan.files.filterNot { f -> gone.any { f.path == it || f.path.startsWith("$it/") } })
                trash = withContext(Dispatchers.IO) { Trash.list() }
                if (moved.size < items.size) toast("Not moved: ${items.size - moved.size}")
                if (moved.isNotEmpty()) scope.launch {
                    val result = snack.showSnackbar(
                        "In trash: ${moved.size}", "Undo", duration = SnackbarDuration.Long
                    )
                    if (result == SnackbarResult.ActionPerformed) work {
                        withContext(Dispatchers.IO) { moved.forEach { Trash.restore(ctx, it) } }
                        filesRound++
                    }
                }
            }
        },
        restore = { item ->
            work {
                if (!withContext(Dispatchers.IO) { Trash.restore(ctx, item) }) toast("Couldn't restore item")
                filesRound++
            }
        },
        erase = { items ->
            work {
                trash = withContext(Dispatchers.IO) { Trash.erase(items); Trash.list() }
                val (total, free) = Scanner.space()
                scan = scan.copy(total = total, free = free)
            }
        },
        settings = { leftForApp = true; ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$it"))) },
        uninstall = { leftForApp = true; ctx.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$it"))) },
        clearCache = { pkg -> shell("External cache cleared") { it.clearExternalCache(pkg) } },
        clearData = { pkg -> shell("Data cleared") { it.clearData(pkg) } },
        trimCaches = { shell("Cache cleared") { it.trimCaches() } },
        view = { path ->
            runCatching {
                val file = java.io.File(path)
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }.onFailure { toast("No app can open this file") }
        }
    )

    Screen(
        scan = scan, progress = progress, working = working, filesOk = filesOk, usageOk = usageOk, shizuku = shizuku,
        onRefresh = { filesRound++; appsRound++ },
        onFilesPermission = { open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) },
        onUsagePermission = { open(Settings.ACTION_USAGE_ACCESS_SETTINGS, own = false) },
        onShizuku = { if (shizuku == Shizu.State.NO_PERMISSION) Shizuku.requestPermission(1) else filesRound++ },
        trash = trash, snack = snack, actions = actions
    )
}
