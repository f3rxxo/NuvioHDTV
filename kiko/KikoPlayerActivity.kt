package com.nuvio.tv.kiko

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import java.io.File

/** Remembers where each local file was left off. */
object KikoResume {
    private const val PREFS = "kiko_resume"

    fun get(context: Context, path: String): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(path, 0L)

    fun set(context: Context, path: String, positionMs: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(path, positionMs).apply()
    }

    fun clear(context: Context, path: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(path).apply()
    }
}

/** Keeps the last crash so the file browser can show it on the next start. */
object KikoCrash {
    private const val PREFS = "kiko_crash"
    private const val KEY = "last"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY, rootCauseText(error))
                    .commit()
            } catch (_: Throwable) {
                // nothing more to do
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The deepest cause is the useful part; the wrappers above it only say "unable to start activity". */
    private fun rootCauseText(error: Throwable): String {
        var root = error
        var guard = 0
        while (root.cause != null && root.cause !== root && guard < 10) {
            root = root.cause!!
            guard++
        }
        return android.util.Log.getStackTraceString(root).lines().take(12).joinToString("\n")
    }

    fun last(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}

/** Plays local files with Media3, with the files of the same folder queued as a playlist. */
@OptIn(UnstableApi::class)
class KikoPlayerActivity : ComponentActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var controls: PlayerControlView
    private val handler = Handler(Looper.getMainLooper())
    private val saveTick = object : Runnable {
        override fun run() {
            saveProgress()
            handler.postDelayed(this, 10_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val paths = intent.getStringArrayExtra(EXTRA_PATHS)
        if (paths == null || paths.isEmpty()) {
            finish()
            return
        }
        val startIndex = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, paths.size - 1)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // NuvioTV replaces the stock PlayerView layout and drops its controller, so the controls are added separately.
        playerView = PlayerView(this).apply {
            useController = false
        }
        controls = PlayerControlView(this).apply {
            showTimeoutMs = 4000
            setShowSubtitleButton(true)
        }
        val root = FrameLayout(this)
        root.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(
            controls,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        setContentView(root)

        val exo = ExoPlayer.Builder(
            this,
            DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        ).build()
        player = exo
        playerView.player = exo
        controls.player = exo
        controls.show()

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(this@KikoPlayerActivity, "Cannot play this file: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                    oldPosition.mediaItem?.mediaId?.let { KikoResume.clear(this@KikoPlayerActivity, it) }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    exo.currentMediaItem?.mediaId?.let { KikoResume.clear(this@KikoPlayerActivity, it) }
                }
            }
        })

        exo.setMediaItems(paths.map { buildItem(it) })
        val resume = KikoResume.get(this, paths[startIndex])
        exo.seekTo(startIndex, if (resume > 5_000L) resume else 0L)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun buildItem(path: String): MediaItem {
        val file = File(path)
        val builder = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaId(path)
        val subtitles = findSubtitles(file)
        if (subtitles.isNotEmpty()) builder.setSubtitleConfigurations(subtitles)
        return builder.build()
    }

    /** Picks up files such as Movie.srt or Movie.en.srt that sit next to Movie.mkv. */
    private fun findSubtitles(video: File): List<MediaItem.SubtitleConfiguration> {
        val folder = video.parentFile ?: return emptyList()
        val base = video.nameWithoutExtension
        val listed = try { folder.listFiles() } catch (_: SecurityException) { null }
        val files = listed ?: return emptyList()
        val result = ArrayList<MediaItem.SubtitleConfiguration>()
        for (file in files.sortedBy { it.name }) {
            if (!file.isFile || !file.name.startsWith("$base.", ignoreCase = true)) continue
            val mime = when (file.extension.lowercase()) {
                "srt" -> MimeTypes.APPLICATION_SUBRIP
                "vtt" -> MimeTypes.TEXT_VTT
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                else -> continue
            }
            val language = file.nameWithoutExtension.substring(base.length).trim('.').takeIf { it.isNotEmpty() }
            result.add(
                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
                    .setMimeType(mime)
                    .setLanguage(language)
                    .setLabel(language ?: file.name)
                    .build()
            )
        }
        return result
    }

    private fun saveProgress() {
        val exo = player ?: return
        val path = exo.currentMediaItem?.mediaId ?: return
        val position = exo.currentPosition
        val duration = exo.duration
        if (duration > 0 && position > duration * 0.95) {
            KikoResume.clear(this, path)
        } else if (position > 5_000L) {
            KikoResume.set(this, path, position)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && !controls.isFullyVisible) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    controls.show()
                    controls.requestFocus()
                    return true
                }
            }
        }
        return controls.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        handler.postDelayed(saveTick, 10_000L)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(saveTick)
        saveProgress()
        player?.pause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(saveTick)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PATHS = "paths"
        const val EXTRA_INDEX = "index"
    }
}
