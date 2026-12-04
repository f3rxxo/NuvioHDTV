package com.nuvio.tv.kiko

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Base64
import com.nuvio.tv.ui.navigation.Screen
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Glue between local files and NuvioTV's own player and Continue Watching list.
 *
 * A local file is stored as an ordinary movie whose id is "kikolocal_" followed by its path, so the
 * existing watch-progress code saves, resumes and lists it like any other title.
 */
object KikoPlayback {
    private const val PREFIX = "kikolocal_"

    fun contentId(file: File): String =
        PREFIX + Base64.encodeToString(
            file.absolutePath.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )

    fun isLocal(contentId: String?): Boolean = contentId != null && contentId.startsWith(PREFIX)

    fun fileFor(contentId: String): File =
        File(String(Base64.decode(contentId.removePrefix(PREFIX), Base64.URL_SAFE), Charsets.UTF_8))

    /** True while the file can be read, so a card for an unplugged drive says "unavailable". */
    fun isAvailable(contentId: String): Boolean =
        try {
            fileFor(contentId).let { it.isFile && it.canRead() }
        } catch (_: Exception) {
            false
        }

    fun displayName(file: File): String = file.nameWithoutExtension.replace('_', ' ').trim().ifEmpty { file.name }

    /** Route of NuvioTV's player for a local file. A null [name] falls back to the file name. */
    fun route(
        file: File,
        name: String? = null,
        poster: String? = null,
        backdrop: String? = null,
        startFromBeginning: Boolean = false,
        returnToHome: Boolean = false
    ): String {
        val id = contentId(file)
        val shownName = name?.takeIf { it.isNotBlank() } ?: displayName(file)
        return Screen.Player.createRoute(
            streamUrl = Uri.fromFile(file).toString(),
            title = shownName,
            contentId = id,
            contentType = "movie",
            contentName = shownName,
            poster = poster ?: backdrop,
            backdrop = backdrop ?: poster,
            videoId = id,
            filename = file.name,
            videoSize = file.length(),
            startFromBeginning = startFromBeginning,
            returnToHomeOnBack = returnToHome
        )
    }

    /**
     * A still frame of the video, saved once and reused as the card picture in Continue Watching.
     * Returns null when no frame could be read within a few seconds.
     */
    fun thumbnail(context: Context, file: File): String? {
        val folder = File(context.filesDir, "kiko_thumbs").apply { mkdirs() }
        val name = MessageDigest.getInstance("SHA-1")
            .digest(file.absolutePath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val target = File(folder, "$name.jpg")
        if (target.exists() && target.length() > 0) return Uri.fromFile(target).toString()

        val executor = Executors.newSingleThreadExecutor()
        return try {
            val job = executor.submit<Boolean> { extractFrame(file, target) }
            if (job.get(5, TimeUnit.SECONDS)) Uri.fromFile(target).toString() else null
        } catch (_: Exception) {
            null
        } finally {
            executor.shutdown()
        }
    }

    private fun extractFrame(file: File, target: File): Boolean {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = retriever.getFrameAtTime(durationMs / 10 * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(-1) ?: return false
            val width = 640
            val height = (frame.height * width / frame.width.coerceAtLeast(1)).coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(frame, width, height, true)
            val temp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(temp).use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            if (scaled !== frame) scaled.recycle()
            frame.recycle()
            return temp.renameTo(target)
        } catch (_: Exception) {
            return false
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
                // nothing to do
            }
        }
    }
}
