package com.nuvio.tv.kiko

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Usb
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.nuvio.tv.ui.screens.settings.SettingsActionRow
import com.nuvio.tv.ui.screens.settings.SettingsDetailHeader
import com.nuvio.tv.ui.screens.settings.SettingsGroupCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Route of the Local Files screen inside NuvioTV. */
const val KIKO_ROUTE = "kiko_files"

private sealed class FileRow(val key: String) {
    class Drive(val label: String, val dir: File, val removable: Boolean) : FileRow("drive:" + dir.absolutePath)
    class Eject(val label: String, val dir: File) : FileRow("eject:" + dir.absolutePath)
    class Up(val parent: File?) : FileRow("up")
    class Folder(val dir: File) : FileRow("dir:" + dir.absolutePath)
    class Video(val file: File) : FileRow("file:" + file.absolutePath)
    class Message(val text: String) : FileRow("message")
}

private val VIDEO_EXTENSIONS = setOf(
    "mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts", "wmv", "webm",
    "mpg", "mpeg", "flv", "3gp", "ogv", "vob"
)

private fun findActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun hasAccess(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= 30) {
        Environment.isExternalStorageManager()
    } else {
        context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

private fun requestAccess(context: Context) {
    if (Build.VERSION.SDK_INT >= 30) {
        val pkg = Uri.parse("package:${context.packageName}")
        val attempts = listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        )
        for (intent in attempts) {
            try {
                context.startActivity(intent)
                return
            } catch (_: Exception) {
                // try the next screen
            }
        }
        Toast.makeText(
            context,
            "Run once from a computer: adb shell appops set ${context.packageName} MANAGE_EXTERNAL_STORAGE allow",
            Toast.LENGTH_LONG
        ).show()
    } else {
        findActivity(context)?.requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
    }
}

/** Apps cannot unmount a drive themselves, so this opens the system storage settings where Eject lives. */
private fun openEjectSettings(context: Context, label: String) {
    val attempts = listOf(
        Intent(Settings.ACTION_MEMORY_CARD_SETTINGS),
        Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
        Intent(Settings.ACTION_SETTINGS)
    )
    for (intent in attempts) {
        try {
            context.startActivity(intent)
            Toast.makeText(context, "Choose \"$label\" and select Eject", Toast.LENGTH_LONG).show()
            return
        } catch (_: Exception) {
            // try the next screen
        }
    }
    Toast.makeText(context, "Could not open the system storage settings", Toast.LENGTH_LONG).show()
}

private fun storageDrives(context: Context): List<FileRow.Drive> {
    val out = ArrayList<FileRow.Drive>()
    if (Build.VERSION.SDK_INT >= 30) {
        val manager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        for (volume in manager.storageVolumes) {
            val dir = volume.directory ?: continue
            val state = volume.state
            if (state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY) {
                out.add(FileRow.Drive(volume.getDescription(context), dir, volume.isRemovable))
            }
        }
    }
    if (out.isEmpty()) {
        File("/storage").listFiles()
            ?.filter { it.isDirectory && it.name != "self" && it.canRead() }
            ?.sortedBy { it.name }
            ?.forEach {
                if (it.name == "emulated") out.add(FileRow.Drive("Internal storage", File(it, "0"), false))
                else out.add(FileRow.Drive("Drive ${it.name}", it, true))
            }
    }
    return out
}

private fun buildRows(context: Context, dir: File?, drives: List<FileRow.Drive>): List<FileRow> {
    val rows = ArrayList<FileRow>()
    if (dir == null) {
        for (drive in drives) {
            rows.add(drive)
            if (drive.removable) rows.add(FileRow.Eject(drive.label, drive.dir))
        }
        if (rows.isEmpty()) rows.add(FileRow.Message("No storage found. Plug in the drive and come back."))
        return rows
    }
    val isDriveRoot = drives.any { it.dir == dir }
    rows.add(FileRow.Up(if (isDriveRoot) null else dir.parentFile))
    val children = try { dir.listFiles() } catch (_: SecurityException) { null }
    if (children == null) {
        rows.add(FileRow.Message("This folder cannot be read."))
        return rows
    }
    children.filter { it.isDirectory && !it.name.startsWith(".") }
        .sortedWith(Comparator { a, b -> naturalCompare(a.name, b.name) })
        .forEach { rows.add(FileRow.Folder(it)) }
    children.filter { it.isFile && it.extension.lowercase() in VIDEO_EXTENSIONS }
        .sortedWith(Comparator { a, b -> naturalCompare(a.name, b.name) })
        .forEach { rows.add(FileRow.Video(it)) }
    if (rows.size == 1) rows.add(FileRow.Message("No video files in this folder."))
    return rows
}

/** Compares names so that "Episode 2" sorts before "Episode 10". */
private fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            var ie = i
            while (ie < a.length && a[ie].isDigit()) ie++
            var je = j
            while (je < b.length && b[je].isDigit()) je++
            val na = a.substring(i, ie).trimStart('0')
            val nb = b.substring(j, je).trimStart('0')
            if (na.length != nb.length) return na.length - nb.length
            val c = na.compareTo(nb)
            if (c != 0) return c
            i = ie
            j = je
        } else {
            val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (c != 0) return c
            i++
            j++
        }
    }
    return (a.length - i) - (b.length - j)
}

/**
 * Local Files inside NuvioTV, built from the same rows as the settings screens. [onPlay] receives the
 * file and a thumbnail address for its Continue Watching card.
 */
@Composable
fun KikoFilesScreen(onPlay: (File, String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var access by remember { mutableStateOf(hasAccess(context)) }
    var reload by remember { mutableIntStateOf(0) }
    var currentDir by remember { mutableStateOf<File?>(null) }
    var focusKey by remember { mutableStateOf<String?>(null) }
    var preparing by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val owner = findActivity(context) as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                access = hasAccess(context)
                if (currentDir?.exists() != true) currentDir = null
                reload++
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    val drives = remember(access, reload) { if (access) storageDrives(context) else emptyList() }
    val rows = remember(access, reload, currentDir) { if (access) buildRows(context, currentDir, drives) else emptyList() }

    BackHandler(enabled = currentDir != null) {
        val dir = currentDir
        if (dir != null) {
            val isDriveRoot = drives.any { it.dir == dir }
            focusKey = if (isDriveRoot) "drive:" + dir.absolutePath else "dir:" + dir.absolutePath
            currentDir = if (isDriveRoot) null else dir.parentFile
        }
    }

    val listState = rememberLazyListState()
    val requesters = remember { HashMap<String, FocusRequester>() }

    LaunchedEffect(rows) {
        if (rows.isEmpty()) return@LaunchedEffect
        val index = rows.indexOfFirst { it.key == focusKey }.let { if (it < 0) 0 else it }
        listState.scrollToItem(index)
        delay(60)
        try {
            requesters[rows[index].key]?.requestFocus()
        } catch (_: Exception) {
            // the row may not be on screen yet
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 24.dp, end = 48.dp, top = 24.dp)
    ) {
        SettingsDetailHeader(
            title = "Local Files",
            subtitle = when {
                !access -> "Allow file access to browse your drives"
                currentDir != null -> currentDir!!.absolutePath
                else -> "Drives connected to this device"
            }
        )

        if (!access) {
            SettingsGroupCard {
                SettingsActionRow(
                    title = "Allow access to files",
                    subtitle = "Needed to read your USB drive. Turn on \"Allow access to manage all files\", then come back.",
                    onClick = { requestAccess(context) },
                    leadingIcon = Icons.Default.Folder,
                    modifier = Modifier.focusRequester(requesters.getOrPut("grant") { FocusRequester() })
                )
            }
            LaunchedEffect(Unit) {
                delay(60)
                try {
                    requesters["grant"]?.requestFocus()
                } catch (_: Exception) {
                    // not on screen yet
                }
            }
            return@Column
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 48.dp)
        ) {
            items(rows, key = { it.key }) { row ->
                val requester = requesters.getOrPut(row.key) { FocusRequester() }
                val rowModifier = Modifier.focusRequester(requester)
                when (row) {
                    is FileRow.Drive -> SettingsActionRow(
                        title = row.label,
                        subtitle = (if (row.removable) "Removable drive" else "Internal storage") +
                            " · " + Formatter.formatFileSize(context, row.dir.freeSpace) + " free",
                        onClick = {
                            focusKey = null
                            currentDir = row.dir
                        },
                        leadingIcon = if (row.removable) Icons.Default.Usb else Icons.Default.SdStorage,
                        modifier = rowModifier
                    )
                    is FileRow.Eject -> SettingsActionRow(
                        title = "Safely remove " + row.label,
                        subtitle = "Opens system storage settings, where you select Eject",
                        onClick = { openEjectSettings(context, row.label) },
                        leadingIcon = Icons.Default.Eject,
                        modifier = rowModifier
                    )
                    is FileRow.Up -> SettingsActionRow(
                        title = "Up",
                        subtitle = null,
                        onClick = {
                            val dir = currentDir
                            focusKey = if (dir != null) {
                                if (drives.any { it.dir == dir }) "drive:" + dir.absolutePath else "dir:" + dir.absolutePath
                            } else null
                            currentDir = row.parent
                        },
                        leadingIcon = Icons.Default.ArrowUpward,
                        modifier = rowModifier
                    )
                    is FileRow.Folder -> SettingsActionRow(
                        title = row.dir.name,
                        subtitle = null,
                        onClick = {
                            focusKey = null
                            currentDir = row.dir
                        },
                        leadingIcon = Icons.Default.Folder,
                        modifier = rowModifier
                    )
                    is FileRow.Video -> SettingsActionRow(
                        title = row.file.name,
                        subtitle = Formatter.formatFileSize(context, row.file.length()),
                        onClick = {
                            if (!preparing) {
                                preparing = true
                                scope.launch {
                                    val thumbnail = withContext(Dispatchers.IO) { KikoPlayback.thumbnail(context, row.file) }
                                    preparing = false
                                    onPlay(row.file, thumbnail)
                                }
                            }
                        },
                        trailingIcon = Icons.Default.PlayArrow,
                        leadingIcon = Icons.Default.Movie,
                        modifier = rowModifier
                    )
                    is FileRow.Message -> SettingsActionRow(
                        title = row.text,
                        subtitle = null,
                        onClick = {},
                        enabled = false,
                        modifier = rowModifier
                    )
                }
            }
        }
    }
}
