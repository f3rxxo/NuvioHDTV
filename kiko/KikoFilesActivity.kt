package com.nuvio.tv.kiko

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.io.File

/** Simple D-pad friendly browser for USB drives and internal storage. */
class KikoFilesActivity : ComponentActivity() {

    private enum class Kind { UP, ROOT, DIR, VIDEO }

    private data class Entry(val label: String, val file: File?, val kind: Kind)

    private lateinit var container: FrameLayout
    private var titleView: TextView? = null
    private var listView: ListView? = null
    private var adapter: EntryAdapter? = null
    private var currentDir: File? = null
    private var roots: List<Pair<String, File>> = emptyList()
    private val positionStack = ArrayList<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KikoCrash.install(this)
        container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(container)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (hasAccess() && currentDir != null) {
                    goUp()
                } else {
                    finish()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (hasAccess()) {
            if (listView == null) showBrowser()
            else adapter?.notifyDataSetChanged() // refresh resume markers
        } else {
            showPermissionScreen()
        }
    }

    // ---------- permission ----------

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val pkg = Uri.parse("package:$packageName")
            val attempts = listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            )
            for (intent in attempts) {
                try {
                    startActivity(intent)
                    return
                } catch (_: Exception) {
                    // try the next screen
                }
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasAccess()) showBrowser()
    }

    private fun showPermissionScreen() {
        listView = null
        adapter = null
        titleView = null
        container.removeAllViews()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(80), dp(40), dp(80), dp(40))
        }
        box.addView(TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            text = "Local Files needs access to files on this device so it can read your USB drive.\n\n" +
                "Press the button, then switch \"Allow access to manage all files\" on.\n\n" +
                "If no settings screen opens, run this once from a computer:\n" +
                "adb shell appops set $packageName MANAGE_EXTERNAL_STORAGE allow"
        })
        val button = Button(this).apply {
            text = "Grant access"
            setOnClickListener { requestAccess() }
        }
        box.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(32)
        })
        container.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        button.requestFocus()
    }

    // ---------- browser ----------

    private fun showBrowser() {
        container.removeAllViews()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(32), dp(48), dp(24))
        }
        val title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(0, 0, 0, dp(16))
        }
        val list = ListView(this).apply {
            divider = ColorDrawable(0x22FFFFFF)
            dividerHeight = 1
            selector = ColorDrawable(0x44FFFFFF)
            isFocusable = true
            setOnItemClickListener { _, _, position, _ -> onEntryClicked(position) }
        }
        column.addView(title)
        val crash = KikoCrash.last(this)
        if (crash != null) {
            column.addView(TextView(this).apply {
                setTextColor(Color.parseColor("#FF8A80"))
                textSize = 12f
                maxLines = 14
                text = "Last player error (photo this and send it):\n" + crash
                setPadding(0, 0, 0, dp(12))
            })
        }
        column.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        container.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        titleView = title
        listView = list
        adapter = EntryAdapter(emptyList())
        list.adapter = adapter
        positionStack.clear()
        showDir(null, 0)
        list.requestFocus()
    }

    private fun storageRoots(): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        if (Build.VERSION.SDK_INT >= 30) {
            val manager = getSystemService(Context.STORAGE_SERVICE) as StorageManager
            for (volume in manager.storageVolumes) {
                val dir = volume.directory ?: continue
                val state = volume.state
                if (state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY) {
                    out.add(volume.getDescription(this) to dir)
                }
            }
        }
        if (out.isEmpty()) {
            File("/storage").listFiles()
                ?.filter { it.isDirectory && it.name != "self" && it.canRead() }
                ?.sortedBy { it.name }
                ?.forEach {
                    if (it.name == "emulated") out.add("Internal storage" to File(it, "0"))
                    else out.add("Drive ${it.name}" to it)
                }
        }
        return out
    }

    private fun showDir(dir: File?, restorePosition: Int) {
        currentDir = dir
        val entries = ArrayList<Entry>()
        if (dir == null) {
            roots = storageRoots()
            titleView?.text = "Local Files"
            for ((label, file) in roots) entries.add(Entry(label, file, Kind.ROOT))
            if (entries.isEmpty()) entries.add(Entry("No storage found. Plug in the drive and reopen.", null, Kind.UP))
        } else {
            titleView?.text = dir.absolutePath
            entries.add(Entry("..", dir.parentFile, Kind.UP))
            val children = try { dir.listFiles() } catch (_: SecurityException) { null }
            if (children == null) {
                entries.add(Entry("Cannot read this folder", null, Kind.UP))
            } else {
                children.filter { it.isDirectory && !it.name.startsWith(".") }
                    .sortedWith(Comparator { a, b -> naturalCompare(a.name, b.name) })
                    .forEach { entries.add(Entry(it.name + "/", it, Kind.DIR)) }
                children.filter { isVideo(it) }
                    .sortedWith(Comparator { a, b -> naturalCompare(a.name, b.name) })
                    .forEach { entries.add(Entry(it.name, it, Kind.VIDEO)) }
            }
        }
        adapter?.replace(entries)
        listView?.setSelection(restorePosition.coerceIn(0, (entries.size - 1).coerceAtLeast(0)))
    }

    private fun goUp() {
        val dir = currentDir ?: return
        val restore = if (positionStack.isNotEmpty()) positionStack.removeAt(positionStack.size - 1) else 0
        val isRoot = roots.any { it.second == dir }
        val parent = dir.parentFile
        showDir(if (isRoot || parent == null) null else parent, restore)
    }

    private fun onEntryClicked(position: Int) {
        val entry = adapter?.getItem(position) ?: return
        when (entry.kind) {
            Kind.UP -> if (entry.file != null) goUp()
            Kind.ROOT, Kind.DIR -> {
                val target = entry.file ?: return
                positionStack.add(position)
                showDir(target, 0)
            }
            Kind.VIDEO -> playVideo(entry)
        }
    }

    private fun playVideo(entry: Entry) {
        KikoCrash.clear(this)
        val videos = (0 until (adapter?.count ?: 0))
            .mapNotNull { adapter?.getItem(it) }
            .filter { it.kind == Kind.VIDEO && it.file != null }
        val index = videos.indexOfFirst { it === entry }.coerceAtLeast(0)
        startActivity(Intent(this, KikoPlayerActivity::class.java).apply {
            putExtra(KikoPlayerActivity.EXTRA_PATHS, videos.map { it.file!!.absolutePath }.toTypedArray())
            putExtra(KikoPlayerActivity.EXTRA_INDEX, index)
        })
    }

    private inner class EntryAdapter(items: List<Entry>) : ArrayAdapter<Entry>(this@KikoFilesActivity, 0, ArrayList(items)) {
        fun replace(items: List<Entry>) {
            clear()
            addAll(items)
            notifyDataSetChanged()
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = (convertView as? TextView) ?: TextView(context).apply {
                setTextColor(Color.WHITE)
                textSize = 22f
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }
            val entry = getItem(position)!!
            val prefix = when (entry.kind) {
                Kind.UP -> "⬆  "
                Kind.ROOT -> "💾  "
                Kind.DIR -> "📁  "
                Kind.VIDEO -> "▶  "
            }
            var text = prefix + entry.label
            if (entry.kind == Kind.VIDEO && entry.file != null) {
                val saved = KikoResume.get(context, entry.file.absolutePath)
                if (saved > 0) text += "   (resume ${formatTime(saved)})"
            }
            view.text = text
            return view
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private companion object {
        val VIDEO_EXTENSIONS = setOf(
            "mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts", "wmv", "webm",
            "mpg", "mpeg", "flv", "3gp", "ogv", "vob"
        )

        fun isVideo(file: File): Boolean =
            file.isFile && file.extension.lowercase() in VIDEO_EXTENSIONS

        /** Compares names so that "Episode 2" sorts before "Episode 10". */
        fun naturalCompare(a: String, b: String): Int {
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
    }
}
