package com.nuvio.tv.kiko

import android.content.Context
import com.nuvio.tv.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * TMDB metadata for local files: filename parsing, TMDB lookups (with the IMDb id NuvioTV uses for
 * its own titles), a small on-device cache and a library folder that can be scanned in one go.
 */
object KikoMetadata {
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p/"
    private const val PREFS = "kiko_library"
    private const val KEY_ROOT = "root"
    private const val CACHE_FILE = "kiko_metadata_v2.json"
    private val VIDEO_EXTENSIONS = setOf(
        "mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts", "wmv", "webm",
        "mpg", "mpeg", "flv", "3gp", "ogv", "vob"
    )

    class Meta(
        val matched: Boolean,
        val title: String,
        val year: String?,
        val overview: String?,
        val poster: String?,
        val backdrop: String?,
        val season: Int?,
        val episode: Int?,
        val episodeTitle: String?,
        val imdbId: String?
    ) {
        val isEpisode: Boolean get() = season != null && episode != null

        private fun code(): String = "S%02dE%02d".format(season ?: 0, episode ?: 0)

        /** Text for the file list. */
        fun label(): String = when {
            isEpisode -> title + " · " + code() + (episodeTitle?.let { " · $it" } ?: "")
            year != null -> "$title ($year)"
            else -> title
        }

        /** Text for a Continue Watching card that has no series entry behind it. */
        fun cardName(): String = if (isEpisode) "$title ${code()}" else title

        fun toJson(): JSONObject = JSONObject().apply {
            put("matched", matched)
            put("title", title)
            put("year", year ?: JSONObject.NULL)
            put("overview", overview ?: JSONObject.NULL)
            put("poster", poster ?: JSONObject.NULL)
            put("backdrop", backdrop ?: JSONObject.NULL)
            put("season", season ?: JSONObject.NULL)
            put("episode", episode ?: JSONObject.NULL)
            put("episodeTitle", episodeTitle ?: JSONObject.NULL)
            put("imdbId", imdbId ?: JSONObject.NULL)
        }

        companion object {
            fun fromJson(o: JSONObject): Meta = Meta(
                matched = o.optBoolean("matched", false),
                title = o.optString("title"),
                year = o.optStringOrNull("year"),
                overview = o.optStringOrNull("overview"),
                poster = o.optStringOrNull("poster"),
                backdrop = o.optStringOrNull("backdrop"),
                season = if (o.isNull("season")) null else o.optInt("season"),
                episode = if (o.isNull("episode")) null else o.optInt("episode"),
                episodeTitle = o.optStringOrNull("episodeTitle"),
                imdbId = o.optStringOrNull("imdbId")
            )
        }
    }

    private fun JSONObject.optStringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

    val hasKey: Boolean get() = BuildConfig.TMDB_API_KEY.isNotBlank()

    /** Why the last scan could not match everything, for the scan message. */
    @Volatile
    var lastError: String? = null

    @Volatile
    var lastScanFailed = 0

    @Volatile
    var lastScanUnmatched = 0

    @Volatile
    var lastScanFound = 0

    @Volatile
    var lastScanKnown = 0

    // ---------- library folder ----------

    fun root(context: Context): File? {
        val path = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ROOT, null) ?: return null
        return File(path)
    }

    fun setRoot(context: Context, dir: File?) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (dir == null) editor.remove(KEY_ROOT) else editor.putString(KEY_ROOT, dir.absolutePath)
        editor.apply()
    }

    // ---------- cache ----------

    private val cache = HashMap<String, Meta>()
    private var loaded = false

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        try {
            val file = File(context.filesDir, CACHE_FILE)
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            for (key in root.keys()) cache[key] = Meta.fromJson(root.getJSONObject(key))
        } catch (_: Exception) {
            // a damaged cache is simply rebuilt
        }
    }

    @Synchronized
    fun cached(context: Context, file: File): Meta? {
        ensureLoaded(context)
        return cache[file.absolutePath]?.takeIf { it.matched }
    }

    /**
     * The readable local file for a title that was matched to this IMDb id (and season/episode), if the
     * drive is plugged in. This is how Continue Watching entries made by NuvioTV find the local copy.
     */
    @Synchronized
    fun findFile(context: Context, imdbId: String, season: Int?, episode: Int?): File? {
        ensureLoaded(context)
        for ((path, meta) in cache) {
            if (!meta.matched || meta.imdbId != imdbId) continue
            if (meta.season != season || meta.episode != episode) continue
            val file = File(path)
            if (file.isFile && file.canRead()) return file
        }
        return null
    }

    class Entry(val file: File, val meta: Meta)

    /** Every matched title whose file can be read right now. A drive that is unplugged contributes nothing. */
    @Synchronized
    fun entries(context: Context): List<Entry> {
        ensureLoaded(context)
        val out = ArrayList<Entry>()
        for ((path, meta) in cache) {
            if (!meta.matched || meta.imdbId == null) continue
            val file = File(path)
            if (file.isFile && file.canRead()) out.add(Entry(file, meta))
        }
        return out
    }

    /** Forgets cached files below [root] that no longer exist, once [root] itself is readable. */
    @Synchronized
    private fun prune(context: Context, root: File) {
        ensureLoaded(context)
        if (!root.isDirectory || root.listFiles() == null) return
        val prefix = root.absolutePath.trimEnd('/') + "/"
        val gone = cache.keys.filter { it.startsWith(prefix) && !File(it).exists() }
        for (key in gone) cache.remove(key)
    }

    @Synchronized
    private fun put(context: Context, file: File, meta: Meta) {
        ensureLoaded(context)
        cache[file.absolutePath] = meta
    }

    @Synchronized
    private fun flush(context: Context) {
        try {
            val root = JSONObject()
            for ((path, meta) in cache) root.put(path, meta.toJson())
            val target = File(context.filesDir, CACHE_FILE)
            val temp = File(context.filesDir, "$CACHE_FILE.tmp")
            temp.writeText(root.toString())
            temp.renameTo(target)
        } catch (_: Exception) {
            // keep working from memory
        }
    }

    @Synchronized
    private fun isKnown(context: Context, file: File): Boolean {
        ensureLoaded(context)
        // A match without an IMDb id is looked up again: the Home rows and Continue Watching need the id.
        return cache[file.absolutePath]?.let { it.matched && it.imdbId != null } == true
    }

    /**
     * Metadata for one file: from the cache, or from TMDB when it is not matched yet. Gives up on the
     * network after a few seconds so playback is never held up for long.
     */
    fun getOrLookup(context: Context, file: File): Meta? {
        val old = cached(context, file)
        if (old != null && (old.imdbId != null || !hasKey)) return old
        if (!hasKey) return null
        val executor = Executors.newSingleThreadExecutor()
        return try {
            val job = executor.submit<Meta?> { lookup(file, Lookup()) }
            val meta = job.get(8, TimeUnit.SECONDS)
            if (meta != null) {
                put(context, file, meta)
                flush(context)
            }
            meta?.takeIf { it.matched } ?: old
        } catch (_: Exception) {
            old
        } finally {
            executor.shutdown()
        }
    }

    // ---------- scanning ----------

    /** Matches every video below [root] that has no metadata yet. Call from a background thread. */
    fun scan(
        context: Context,
        root: File,
        onProgress: (done: Int, total: Int, matched: Int) -> Unit,
        isActive: () -> Boolean
    ): Int {
        if (!hasKey) return 0
        prune(context, root)
        val pending = ArrayList<File>()
        collectVideos(root, 0, pending)
        val todo = pending.filter { !isKnown(context, it) }
        val lookup = Lookup()
        var matched = 0
        var done = 0
        var failed = 0
        var unmatched = 0
        lastError = null
        lastScanFound = pending.size
        lastScanKnown = pending.size - todo.size
        onProgress(0, todo.size, 0)
        for (file in todo) {
            if (!isActive()) break
            val meta = try { lookup(file, lookup) } catch (e: Exception) {
                lastError = e.javaClass.simpleName + ": " + (e.message ?: "")
                null
            }
            if (meta == null) failed++
            else {
                put(context, file, meta)
                if (meta.matched) matched++ else unmatched++
            }
            lastScanFailed = failed
            lastScanUnmatched = unmatched
            done++
            if (done % 10 == 0) flush(context)
            onProgress(done, todo.size, matched)
            Thread.sleep(120)
        }
        flush(context)
        return matched
    }

    private fun collectVideos(dir: File, depth: Int, out: MutableList<File>) {
        if (depth > 8) return
        val listed = try { dir.listFiles() } catch (_: SecurityException) { null }
        val children = listed ?: return
        for (child in children.sortedBy { it.name }) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) collectVideos(child, depth + 1, out)
            else if (child.isFile && child.extension.lowercase() in VIDEO_EXTENSIONS) out.add(child)
        }
    }

    // ---------- filename parsing ----------

    class Parsed(val title: String, val year: Int?, val season: Int?, val episode: Int?, val imdbId: String?)

    private val EPISODE = Regex("""(?i)(?<![a-z0-9])s(\d{1,2})[ ._-]?e(\d{1,3})""")
    private val EPISODE_X = Regex("""(?i)(?<![a-z0-9])(\d{1,2})x(\d{2,3})(?![a-z0-9])""")
    private val YEAR = Regex("""(?<![0-9])((?:19|20)\d{2})(?![0-9])""")
    private val IMDB_ID = Regex("""(?i)(?<![a-z0-9])(tt\d{7,9})(?![0-9])""")
    private val SEASON_FOLDER = Regex("""(?i)^(season ?\d+|s\d+|specials?)$""")
    private val JUNK = Regex(
        """(?i)(?<![a-z0-9])(2160p|1080p|1080i|720p|480p|4k|uhd|blu ?ray|brrip|bdrip|bdremux|remux|web ?dl|webrip|web|hdtv|""" +
            """dvdrip|hdrip|x ?264|x ?265|h ?26[45]|hevc|avc|hdr10|hdr|dv|dts|truehd|atmos|aac|ac3|ddp? ?\d?|proper|repack|""" +
            """extended|unrated|remastered|imax|multi|dual)(?![a-z0-9])"""
    )

    /** Cuts release tags, IMDb ids and the year off a name and returns the title with the year, if any. */
    private fun cleanTitle(raw: String): Pair<String, Int?> {
        var text = raw.replace('.', ' ').replace('_', ' ')
        val junkAt = JUNK.find(text)?.range?.first ?: text.length
        val imdbAt = IMDB_ID.find(text)?.range?.first ?: text.length
        val yearMatch = YEAR.findAll(text).lastOrNull { it.range.first > 0 && it.range.first <= junkAt }
        val cutAt = minOf(junkAt, imdbAt, yearMatch?.range?.first ?: text.length)
        text = text.substring(0, cutAt)
        text = text.replace(Regex("""[\[\]()]"""), " ").replace(Regex("""\s+"""), " ").trim(' ', '-')
        return text to yearMatch?.groupValues?.get(1)?.toIntOrNull()
    }

    fun parse(file: File): Parsed {
        val base = file.nameWithoutExtension.replace('.', ' ').replace('_', ' ')
        var season: Int? = null
        var episode: Int? = null
        var titlePart = base
        val match = EPISODE.find(base) ?: EPISODE_X.find(base)
        if (match != null) {
            season = match.groupValues[1].toIntOrNull()
            episode = match.groupValues[2].toIntOrNull()
            titlePart = base.substring(0, match.range.first)
        }
        var (title, year) = cleanTitle(titlePart)
        if (title.isBlank()) {
            // Names such as "S01E02.mkv" or "movie.mkv": use the folders, skipping "Season 1".
            var folder = file.parentFile
            while (folder != null && SEASON_FOLDER.matches(folder.name.trim())) folder = folder.parentFile
            if (folder != null) {
                val (folderTitle, folderYear) = cleanTitle(folder.name)
                title = folderTitle
                if (year == null) year = folderYear
            }
        } else if (year == null && match == null) {
            file.parentFile?.let { year = cleanTitle(it.name).second }
        }
        // An IMDb id in the file or folder names, such as "Movie (2019) [tt1234567]", is the surest match.
        var imdb: String? = IMDB_ID.find(file.name)?.groupValues?.get(1)
        var folder = file.parentFile
        var depth = 0
        while (imdb == null && folder != null && depth < 2) {
            imdb = IMDB_ID.find(folder.name)?.groupValues?.get(1)
            folder = folder.parentFile
            depth++
        }
        return Parsed(title, year, season, episode, imdb?.lowercase())
    }

    // ---------- TMDB ----------

    private class Show(
        val id: Int,
        val name: String,
        val year: String?,
        val overview: String?,
        val poster: String?,
        val backdrop: String?,
        val imdbId: String?
    )

    class Lookup {
        internal val shows = HashMap<String, Any?>()
        internal val seasons = HashMap<String, JSONObject?>()
    }

    private fun getJson(path: String, params: Map<String, String>): JSONObject? {
        val all = LinkedHashMap<String, String>(params)
        all["api_key"] = BuildConfig.TMDB_API_KEY
        all["language"] = "en-US"
        val query = all.entries.joinToString("&") { it.key + "=" + URLEncoder.encode(it.value, "UTF-8") }
        val connection = URL("https://api.themoviedb.org/3/$path?$query").openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            if (connection.responseCode != 200) {
                lastError = "TMDB answered HTTP ${connection.responseCode}"
                null
            } else JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName + ": " + (e.message ?: "")
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun image(path: String?, size: String): String? =
        path?.takeIf { it.isNotBlank() }?.let { IMAGE_BASE + size + it }

    private fun yearOf(date: String?): String? = date?.takeIf { it.length >= 4 }?.substring(0, 4)

    private fun first(json: JSONObject, name: String = "results"): JSONObject? {
        val results: JSONArray = json.optJSONArray(name) ?: return null
        return if (results.length() > 0) results.optJSONObject(0) else null
    }

    /** Returns null when TMDB could not be reached, so the file is tried again next time. */
    private fun lookup(file: File, state: Lookup): Meta? {
        val parsed = parse(file)
        if (parsed.imdbId != null) {
            val found = getJson("find/${parsed.imdbId}", mapOf("external_source" to "imdb_id")) ?: return null
            val movie = first(found, "movie_results")
            if (movie != null && parsed.season == null) return movieMeta(movie, parsed.imdbId)
            val tv = first(found, "tv_results")
            if (tv != null && parsed.season != null && parsed.episode != null) {
                val show = showFrom(tv, parsed.imdbId)
                return episodeMeta(parsed, show, state)
            }
        }
        if (parsed.title.isBlank()) return unmatched(parsed)
        return if (parsed.season != null && parsed.episode != null) lookupEpisode(parsed, state) else lookupMovie(parsed)
    }

    private fun unmatched(parsed: Parsed) =
        Meta(false, parsed.title, parsed.year?.toString(), null, null, null, parsed.season, parsed.episode, null, null)

    private fun movieMeta(hit: JSONObject, knownImdb: String?): Meta {
        val imdb = knownImdb ?: getJson("movie/${hit.optInt("id")}", emptyMap())?.optStringOrNull("imdb_id")
        return Meta(
            matched = true,
            title = hit.optString("title"),
            year = yearOf(hit.optString("release_date")),
            overview = hit.optStringOrNull("overview"),
            poster = image(hit.optStringOrNull("poster_path"), "w500"),
            backdrop = image(hit.optStringOrNull("backdrop_path"), "w780"),
            season = null,
            episode = null,
            episodeTitle = null,
            imdbId = imdb
        )
    }

    private fun lookupMovie(parsed: Parsed): Meta? {
        val params = LinkedHashMap<String, String>()
        params["query"] = parsed.title
        if (parsed.year != null) params["year"] = parsed.year.toString()
        var json = getJson("search/movie", params) ?: return null
        var hit = first(json)
        if (hit == null && parsed.year != null) {
            params.remove("year")
            json = getJson("search/movie", params) ?: return null
            hit = first(json)
        }
        if (hit == null) return unmatched(parsed)
        return movieMeta(hit, null)
    }

    private fun showFrom(hit: JSONObject, knownImdb: String?): Show {
        val id = hit.optInt("id")
        val imdb = knownImdb ?: getJson("tv/$id/external_ids", emptyMap())?.optStringOrNull("imdb_id")
        return Show(
            id = id,
            name = hit.optString("name"),
            year = yearOf(hit.optString("first_air_date")),
            overview = hit.optStringOrNull("overview"),
            poster = image(hit.optStringOrNull("poster_path"), "w500"),
            backdrop = image(hit.optStringOrNull("backdrop_path"), "w780"),
            imdbId = imdb
        )
    }

    private fun lookupEpisode(parsed: Parsed, state: Lookup): Meta? {
        val showKey = parsed.title.lowercase() + "|" + (parsed.year ?: "")
        if (!state.shows.containsKey(showKey)) {
            val params = LinkedHashMap<String, String>()
            params["query"] = parsed.title
            if (parsed.year != null) params["first_air_date_year"] = parsed.year.toString()
            val json = getJson("search/tv", params) ?: return null
            val hit = first(json)
            state.shows[showKey] = hit?.let { showFrom(it, null) }
        }
        val show = state.shows[showKey] as? Show ?: return unmatched(parsed)
        return episodeMeta(parsed, show, state)
    }

    private fun episodeMeta(parsed: Parsed, show: Show, state: Lookup): Meta {
        val seasonKey = "${show.id}|${parsed.season}"
        if (!state.seasons.containsKey(seasonKey)) {
            state.seasons[seasonKey] = getJson("tv/${show.id}/season/${parsed.season}", emptyMap())
        }
        val episodes = state.seasons[seasonKey]?.optJSONArray("episodes")
        var episodeJson: JSONObject? = null
        if (episodes != null) {
            for (i in 0 until episodes.length()) {
                val candidate = episodes.optJSONObject(i) ?: continue
                if (candidate.optInt("episode_number") == parsed.episode) {
                    episodeJson = candidate
                    break
                }
            }
        }
        return Meta(
            matched = true,
            title = show.name,
            year = show.year,
            overview = episodeJson?.optStringOrNull("overview") ?: show.overview,
            poster = show.poster,
            backdrop = image(episodeJson?.optStringOrNull("still_path"), "w780") ?: show.backdrop,
            season = parsed.season,
            episode = parsed.episode,
            episodeTitle = episodeJson?.optStringOrNull("name"),
            imdbId = show.imdbId
        )
    }
}
