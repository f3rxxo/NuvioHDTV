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
 * A file that TMDB matched is saved under its IMDb id, exactly like a title from an addon: movies as
 * movies, episodes as series entries with "tt1234567:season:episode" ids. A file without a match gets
 * an id of its own ("kikolocal_" plus its path), so it still shows up in Continue Watching.
 */
object KikoPlayback {
    private const val PREFIX = "kikolocal_"

    @Volatile
    private var appContext: Context? = null

    /** Called once from the navigation host so Continue Watching cards can find local files. */
    fun attach(context: Context) {
        appContext = context.applicationContext
        KikoServer.start(context.applicationContext)
    }

    fun contentId(file: File): String =
        PREFIX + Base64.encodeToString(
            file.absolutePath.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )

    fun isLocal(contentId: String?): Boolean = contentId != null && contentId.startsWith(PREFIX)

    fun fileFor(contentId: String): File =
        File(String(Base64.decode(contentId.removePrefix(PREFIX), Base64.URL_SAFE), Charsets.UTF_8))

    private fun isAvailable(contentId: String): Boolean =
        try {
            fileFor(contentId).let { it.isFile && it.canRead() }
        } catch (_: Exception) {
            false
        }

    /** The local file behind a Continue Watching entry, or null when the entry is not a local one. */
    private fun resolve(contentId: String, season: Int?, episode: Int?): File? {
        if (isLocal(contentId)) return fileFor(contentId)
        if (!contentId.startsWith("tt")) return null
        val context = appContext ?: return null
        return KikoMetadata.findFile(context, contentId, season, episode)
    }

    /**
     * True or false for entries that belong to a local file (false while its drive is unplugged), and
     * null for every other entry, which then follows NuvioTV's normal addon check.
     */
    fun localAvailability(contentId: String, season: Int?, episode: Int?): Boolean? {
        if (isLocal(contentId)) return isAvailable(contentId)
        return if (resolve(contentId, season, episode) != null) true else null
    }

    /** Player route for a Continue Watching entry that has a local file, or null to search addons as usual. */
    fun localRoute(
        contentId: String,
        season: Int?,
        episode: Int?,
        name: String?,
        poster: String?,
        backdrop: String?,
        startFromBeginning: Boolean,
        returnToHome: Boolean
    ): String? {
        val file = resolve(contentId, season, episode) ?: return null
        val meta = appContext?.let { KikoMetadata.cached(it, file) }
        return route(
            file = file,
            meta = meta,
            name = name,
            poster = poster,
            backdrop = backdrop,
            startFromBeginning = startFromBeginning,
            returnToHome = returnToHome
        )
    }

    fun displayName(file: File): String = file.nameWithoutExtension.replace('_', ' ').trim().ifEmpty { file.name }

    /** Route of NuvioTV's player for a local file. */
    fun route(
        file: File,
        meta: KikoMetadata.Meta? = null,
        name: String? = null,
        poster: String? = null,
        backdrop: String? = null,
        startFromBeginning: Boolean = false,
        returnToHome: Boolean = false
    ): String {
        val imdb = meta?.imdbId
        val isSeries = imdb != null && meta.isEpisode
        val id = imdb ?: contentId(file)
        val videoId = if (isSeries) "$imdb:${meta?.season}:${meta?.episode}" else id
        val shownName = when {
            isSeries -> meta?.title
            imdb != null -> meta?.title
            else -> meta?.cardName()
        } ?: name?.takeIf { it.isNotBlank() } ?: displayName(file)
        val shownPoster = meta?.poster ?: poster ?: backdrop
        val shownBackdrop = meta?.backdrop ?: backdrop ?: poster
        return Screen.Player.createRoute(
            streamUrl = Uri.fromFile(file).toString(),
            title = shownName,
            year = meta?.year,
            contentId = id,
            contentType = if (isSeries) "series" else "movie",
            contentName = shownName,
            poster = shownPoster,
            backdrop = shownBackdrop,
            videoId = videoId,
            season = if (isSeries) meta?.season else null,
            episode = if (isSeries) meta?.episode else null,
            episodeTitle = if (isSeries) meta?.episodeTitle else null,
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
