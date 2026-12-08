package app.articleaudio

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Semaphore

/**
 * Talks to English Wikipedia: article text, search suggestions and lead pictures. The app's
 * only network use. Every request identifies the app with a contact address, as Wikimedia
 * asks; only a few run at once; and when Wikipedia says "too many requests" the app waits as
 * long as it is told before asking again.
 */
object WikipediaClient {
    private val USER_AGENT =
        "ArticleAudio/${BuildConfig.VERSION_CODE} (https://github.com/gamesbyaaron/Article-Audio; text-to-speech reader for Android)"

    // Separate limits so a screen full of pictures cannot hold up loading an article.
    private val apiGate = Semaphore(2, true)
    private val imageGate = Semaphore(2, true)

    data class Article(val title: String, val text: String, val description: String = "")

    open class FetchException(message: String) : IOException(message)

    /** Wikipedia asked the app to slow down. */
    class BusyException(seconds: Int) :
        FetchException("Wikipedia is busy right now. Try again in ${RetryAfter.describe(seconds)}.")

    /** True while the app is waiting because Wikipedia asked it to slow down. */
    val isBusy: Boolean get() = System.currentTimeMillis() < Prefs.wikiBlockedUntil

    /**
     * Fetches [url]. An [important] request (something the user just asked for) waits out a
     * short slow-down and retries once; a background one gives up straight away.
     */
    private fun request(url: String, important: Boolean, image: Boolean = false): ByteArray {
        val gate = if (image) imageGate else apiGate
        for (attempt in 0..1) {
            val wait = Prefs.wikiBlockedUntil - System.currentTimeMillis()
            if (wait > 0) {
                if (!important || wait > 15_000) throw BusyException((wait / 1000).toInt())
                Thread.sleep(wait)
            }
            gate.acquire()
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("User-Agent", USER_AGENT)
                val code = connection.responseCode
                if (code == 429 || code == 503) {
                    val seconds = RetryAfter.seconds(connection.getHeaderField("Retry-After"))
                    Prefs.wikiBlockedUntil = System.currentTimeMillis() + seconds * 1000L
                    DebugLog.e("Wikipedia asked the app to slow down (HTTP $code); waiting $seconds s")
                    if (attempt == 0 && important && seconds <= 15) continue
                    throw BusyException(seconds)
                }
                if (code != 200) throw FetchException("Wikipedia answered with HTTP $code")
                return connection.inputStream.use { it.readBytes() }
            } finally {
                connection.disconnect()
                gate.release()
            }
        }
        throw BusyException(RetryAfter.DEFAULT_SECONDS)
    }

    /** One search suggestion. */
    data class SearchResult(val title: String, val description: String, val thumbnail: String?)

    /** A free-licensed lead picture for an article, with its credit line. */
    class Picture(val bytes: ByteArray, val credit: String)

    /** Articles whose titles start with [query], as Wikipedia's own search box suggests them. */
    fun search(query: String): List<SearchResult> {
        val json = getJson(
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2" +
                "&generator=prefixsearch&gpsnamespace=0&gpslimit=12&redirects=1" +
                "&prop=pageimages|description&piprop=thumbnail&pithumbsize=120&pilicense=free" +
                "&gpssearch=" + URLEncoder.encode(query, "UTF-8")
        )
        val pages = json.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        val results = mutableListOf<Pair<Int, SearchResult>>()
        for (i in 0 until pages.length()) {
            val page = pages.getJSONObject(i)
            results += page.optInt("index", i) to SearchResult(
                title = page.optString("title"),
                description = page.optString("description"),
                thumbnail = page.optJSONObject("thumbnail")?.optString("source")?.ifEmpty { null },
            )
        }
        return results.sortedBy { it.first }.map { it.second }
    }

    /**
     * Today's featured article and most-read titles from Wikipedia's daily feed, for a UTC day
     * written "2026/11/17". Null if that day's feed is not there yet. Tries the feed's address
     * on Wikipedia first and Wikimedia's API address second.
     */
    fun fetchFeed(day: String): Pair<String?, List<String>>? {
        val addresses = listOf(
            "https://en.wikipedia.org/api/rest_v1/feed/featured/$day",
            "https://api.wikimedia.org/feed/v1/wikipedia/en/featured/$day",
        )
        for (address in addresses) {
            val json = try {
                getJson(address)
            } catch (t: Throwable) {
                DebugLog.e("Feed not available at $address: ${t.message}")
                continue
            }
            fun title(o: JSONObject): String? =
                o.optJSONObject("titles")?.optString("normalized")?.ifEmpty { null }
                    ?: o.optString("title").ifEmpty { null }?.replace('_', ' ')
            val tfa = json.optJSONObject("tfa")?.let { title(it) }
            val articles = json.optJSONObject("mostread")?.optJSONArray("articles")
            val mostRead = (0 until (articles?.length() ?: 0)).mapNotNull { articles!!.optJSONObject(it)?.let { o -> title(o) } }
            if (tfa == null && mostRead.isEmpty()) continue
            return tfa to mostRead
        }
        return null
    }

    /** Short descriptions and free-licensed thumbnails for several titles at once. */
    fun details(titles: List<String>, important: Boolean = true): Map<String, SearchResult> {
        if (titles.isEmpty()) return emptyMap()
        val json = getJson(important = important, url =
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&redirects=1" +
                "&prop=pageimages|description&piprop=thumbnail&pithumbsize=320&pilicense=free" +
                "&titles=" + URLEncoder.encode(titles.take(50).joinToString("|"), "UTF-8")
        )
        val query = json.optJSONObject("query") ?: return emptyMap()
        // Map each asked-for title through any normalising or redirect to the page that answered.
        val renamed = mutableMapOf<String, String>()
        for (key in listOf("normalized", "redirects")) {
            val list = query.optJSONArray(key) ?: continue
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                renamed[o.optString("from")] = o.optString("to")
            }
        }
        val pages = query.optJSONArray("pages") ?: return emptyMap()
        val byTitle = (0 until pages.length()).map { pages.getJSONObject(it) }.associateBy { it.optString("title") }
        return titles.mapNotNull { asked ->
            var t = asked
            repeat(2) { renamed[t]?.let { t = it } }
            val page = byTitle[t] ?: return@mapNotNull null
            asked to SearchResult(
                title = page.optString("title"),
                description = page.optString("description"),
                thumbnail = page.optJSONObject("thumbnail")?.optString("source")?.ifEmpty { null },
            )
        }.toMap()
    }

    /** The visible Wikipedia categories of several articles at once, by title. */
    fun categoriesFor(titles: List<String>, important: Boolean = true): Map<String, List<String>> {
        if (titles.isEmpty()) return emptyMap()
        val json = getJson(important = important, url =
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&redirects=1" +
                "&prop=categories&clshow=!hidden&cllimit=max" +
                "&titles=" + URLEncoder.encode(titles.take(50).joinToString("|"), "UTF-8")
        )
        val pages = json.optJSONObject("query")?.optJSONArray("pages") ?: return emptyMap()
        return (0 until pages.length()).associate { i ->
            val page = pages.getJSONObject(i)
            val list = page.optJSONArray("categories")
            page.optString("title") to (0 until (list?.length() ?: 0)).map { list!!.getJSONObject(it).optString("title") }
        }
    }

    /** Articles in a Wikipedia category ("Category:Cold War conflicts"), with descriptions and free pictures. */
    fun categoryMembers(category: String, important: Boolean = true): List<SearchResult> {
        val json = getJson(important = important, url =
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2" +
                "&generator=categorymembers&gcmtype=page&gcmnamespace=0&gcmlimit=40" +
                "&prop=pageimages|description&piprop=thumbnail&pithumbsize=120&pilicense=free" +
                "&gcmtitle=" + URLEncoder.encode(category, "UTF-8")
        )
        val pages = json.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        return (0 until pages.length()).map { i ->
            val page = pages.getJSONObject(i)
            SearchResult(
                title = page.optString("title"),
                description = page.optString("description"),
                thumbnail = page.optJSONObject("thumbnail")?.optString("source")?.ifEmpty { null },
            )
        }
    }

    /** Articles about a topic, most relevant first, from Wikipedia's full-text search. */
    fun searchTopic(query: String, important: Boolean = true): List<SearchResult> {
        val json = getJson(important = important, url =
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2" +
                "&generator=search&gsrnamespace=0&gsrlimit=20" +
                "&prop=pageimages|description&piprop=thumbnail&pithumbsize=120&pilicense=free" +
                "&gsrsearch=" + URLEncoder.encode(query, "UTF-8")
        )
        val pages = json.optJSONObject("query")?.optJSONArray("pages") ?: return emptyList()
        val results = mutableListOf<Pair<Int, SearchResult>>()
        for (i in 0 until pages.length()) {
            val page = pages.getJSONObject(i)
            results += page.optInt("index", i) to SearchResult(
                title = page.optString("title"),
                description = page.optString("description"),
                thumbnail = page.optJSONObject("thumbnail")?.optString("source")?.ifEmpty { null },
            )
        }
        return results.sortedBy { it.first }.map { it.second }
    }

    /**
     * The article's lead picture, only if it is under a free licence (Wikipedia also shows
     * non-free pictures, which may not be reused). Null if there is none.
     */
    fun fetchPicture(title: String, important: Boolean = true): Picture? {
        val json = getJson(important = important, url =
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&redirects=1" +
                "&prop=pageimages&piprop=thumbnail|name&pithumbsize=320&pilicense=free" +
                "&titles=" + URLEncoder.encode(title, "UTF-8")
        )
        val page = json.optJSONObject("query")?.optJSONArray("pages")?.optJSONObject(0) ?: return null
        val source = page.optJSONObject("thumbnail")?.optString("source")?.ifEmpty { null } ?: return null
        val file = page.optString("pageimage").ifEmpty { null } ?: return null

        val info = getJson(important = important, url =
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2" +
                "&prop=imageinfo&iiprop=extmetadata&iiextmetadatafilter=Artist|LicenseShortName|NonFree" +
                "&titles=" + URLEncoder.encode("File:$file", "UTF-8")
        )
        val meta = info.optJSONObject("query")?.optJSONArray("pages")?.optJSONObject(0)
            ?.optJSONArray("imageinfo")?.optJSONObject(0)?.optJSONObject("extmetadata")
        fun value(key: String) = meta?.optJSONObject(key)?.optString("value")?.ifEmpty { null }
        if (value("NonFree")?.lowercase() == "true") return null

        return Picture(request(source, important = false, image = true), ImageCredit.line(value("Artist"), value("LicenseShortName")))
    }

    /** Downloads a picture, such as a search thumbnail. Pictures are never urgent. */
    fun getBytes(url: String): ByteArray = request(url, important = false, image = true)

    private fun getJson(url: String, important: Boolean = true): JSONObject {
        val json = JSONObject(request(url, important).toString(Charsets.UTF_8))
        json.optJSONObject("error")?.let {
            throw FetchException("Wikipedia error: ${it.optString("info", it.toString())}")
        }
        return json
    }

    fun fetchPlainText(title: String): Article {
        val json = getJson(
            "https://en.wikipedia.org/w/api.php?action=query&format=json&formatversion=2" +
                "&prop=extracts|description&explaintext=1&exsectionformat=wiki&redirects=1" +
                "&titles=" + URLEncoder.encode(title, "UTF-8")
        )
        val pages = json.optJSONObject("query")?.optJSONArray("pages")
            ?: throw FetchException("Unexpected answer from Wikipedia")
        val page = pages.getJSONObject(0)
        if (page.optBoolean("missing")) throw FetchException("No article called \"$title\"")
        if (page.optBoolean("invalid")) throw FetchException("\"$title\" is not a valid article title")
        val text = page.optString("extract")
        if (text.isBlank()) throw FetchException("The article has no text to read")
        return Article(page.optString("title", title), text, page.optString("description"))
    }
}
