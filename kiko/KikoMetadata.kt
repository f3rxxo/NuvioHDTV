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
 * TMDB metadata for local files: filename parsing, TMDB lookups, a small on-device cache and a
 * library folder that can be scanned in one go.
 */
object KikoMetadata {
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p/"
    private const val PREFS = "kiko_library"
    private const val KEY_ROOT = "root"
    private const val CACHE_FILE = "kiko_metadata.json"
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
        val episodeTitle: String?
    ) {
        val isEpisode: Boolean get() = season != null && episode != null

        private fun code(): String = "S%02dE%02d".format(season ?: 0, episode ?: 0)

        /** Text for the file list. */
        fun label(): String = when {
            isEpisode -> title + " · " + code() + (episodeTitle?.let { " · $it" } ?: "")
            year != null -> "$title ($year)"
            else -> title
        }

        /** Text for the Continue Watching card. */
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
                episodeTitle = o.optStringOrNull("episodeTitle")
            )
        }
    }

    private fun JSONObject.optStringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

    val hasKey: Boolean get() = BuildConfig.TMDB_API_KEY.isNotBlank()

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
    fun isKnown(context: Context, file: File): Boolean {
        ensureLoaded(context)
        return cache[file.absolutePath]?.matched == true
    }

    /**
     * Metadata for one file: from the cache, or from TMDB when it is not matched yet. Gives up on the
     * network after a few seconds so playback is never held up for long.
     */
    fun getOrLookup(context: Context, file: File): Meta? {
        cached(context, file)?.let { return it }
        if (!hasKey) return null
        val executor = Executors.newSingleThreadExecutor()
        return try {
            val job = executor.submit<Meta?> { lookup(file, Lookup()) }
            val meta = job.get(5, TimeUnit.SECONDS)
            if (meta != null) {
                put(context, file, meta)
                flush(context)
            }
            meta?.takeIf { it.matched }
        } catch (_: Exception) {
            null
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
        val pending = ArrayList<File>()
        collectVideos(root, 0, pending)
        val todo = pending.filter { !isKnown(context, it) }
        val lookup = Lookup()
        var matched = 0
        var done = 0
        onProgress(0, todo.size, 0)
        for (file in todo) {
            if (!isActive()) break
            val meta = lookup(file, lookup)
            if (meta != null) {
                put(context, file, meta)
                if (meta.matched) matched++
            }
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

    class Parsed(val title: String, val year: Int?, val season: Int?, val episode: Int?)

    private val EPISODE = Regex("""(?i)(?<![a-z0-9])s(\d{1,2})[ ._-]?e(\d{1,3})""")
    private val EPISODE_X = Regex("""(?i)(?<![a-z0-9])(\d{1,2})x(\d{2,3})(?![a-z0-9])""")
    private val YEAR = Regex("""(?<![0-9])((?:19|20)\d{2})(?![0-9])""")
    private val SEASON_FOLDER = Regex("""(?i)^(season ?\d+|s\d+|specials?)$""")
    private val JUNK = Regex(
        """(?i)(?<![a-z0-9])(2160p|1080p|1080i|720p|480p|4k|uhd|blu ?ray|brrip|bdrip|bdremux|remux|web ?dl|webrip|web|hdtv|""" +
            """dvdrip|hdrip|x ?264|x ?265|h ?26[45]|hevc|avc|hdr10|hdr|dv|dts|truehd|atmos|aac|ac3|ddp? ?\d?|proper|repack|""" +
            """extended|unrated|remastered|imax|multi|dual)(?![a-z0-9])"""
    )

    /** Cuts release tags and the year off a name and returns the title with the year, if any. */
    private fun cleanTitle(raw: String): Pair<String, Int?> {
        var text = raw.replace('.', ' ').replace('_', ' ')
        val junkAt = JUNK.find(text)?.range?.first ?: text.length
        val yearMatch = YEAR.findAll(text).lastOrNull { it.range.first > 0 && it.range.first <= junkAt }
        val cutAt = minOf(junkAt, yearMatch?.range?.first ?: text.length)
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
        return Parsed(title, year, season, episode)
    }

    // ---------- TMDB ----------

    private class Show(val id: Int, val name: String, val year: String?, val overview: String?, val poster: String?, val backdrop: String?)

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
            if (connection.responseCode != 200) null
            else JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun image(path: String?, size: String): String? =
        path?.takeIf { it.isNotBlank() }?.let { IMAGE_BASE + size + it }

    private fun yearOf(date: String?): String? = date?.takeIf { it.length >= 4 }?.substring(0, 4)

    private fun first(json: JSONObject): JSONObject? {
        val results: JSONArray = json.optJSONArray("results") ?: return null
        return if (results.length() > 0) results.optJSONObject(0) else null
    }

    /** Returns null when TMDB could not be reached, so the file is tried again next time. */
    private fun lookup(file: File, state: Lookup): Meta? {
        val parsed = parse(file)
        if (parsed.title.isBlank()) return unmatched(parsed)
        return if (parsed.season != null && parsed.episode != null) lookupEpisode(parsed, state) else lookupMovie(parsed)
    }

    private fun unmatched(parsed: Parsed) =
        Meta(false, parsed.title, parsed.year?.toString(), null, null, null, parsed.season, parsed.episode, null)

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
        return Meta(
            matched = true,
            title = hit.optString("title", parsed.title),
            year = yearOf(hit.optString("release_date")),
            overview = hit.optStringOrNull("overview"),
            poster = image(hit.optStringOrNull("poster_path"), "w500"),
            backdrop = image(hit.optStringOrNull("backdrop_path"), "w780"),
            season = null,
            episode = null,
            episodeTitle = null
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
            state.shows[showKey] = hit?.let {
                Show(
                    id = it.optInt("id"),
                    name = it.optString("name", parsed.title),
                    year = yearOf(it.optString("first_air_date")),
                    overview = it.optStringOrNull("overview"),
                    poster = image(it.optStringOrNull("poster_path"), "w500"),
                    backdrop = image(it.optStringOrNull("backdrop_path"), "w780")
                )
            }
        }
        val show = state.shows[showKey] as? Show ?: return unmatched(parsed)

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
            episodeTitle = episodeJson?.optStringOrNull("name")
        )
    }
}
