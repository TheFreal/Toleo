package de.freal.toleo.popular

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** What the API knows about a page title: whether it exists, is a disambiguation page, and its categories. */
data class PageMeta(
    /** The page the title resolved to, after normalisation and redirects. */
    val title: String,
    /** The titles asked for that led here. */
    val requested: Set<String>,
    val missing: Boolean,
    val disambiguation: Boolean,
    val categories: List<String>,
)

/** The few MediaWiki calls the finder needs, behind an interface so tests can serve saved pages. */
interface WikiquoteApi {
    suspend fun pages(lang: String, titles: List<String>): List<PageMeta>
    /** Wikitext of [page] (redirects followed), or null if it doesn't exist. */
    suspend fun wikitext(lang: String, page: String): String?
    suspend fun search(lang: String, query: String, limit: Int = 5): List<String>
}

class MediaWikiApi(base: OkHttpClient) : WikiquoteApi {
    // Wikimedia asks for a User-Agent naming the client; the shared client sends the WebView's.
    private val http = base.newBuilder().apply { interceptors().clear() }
        .addInterceptor { it.proceed(it.request().newBuilder().header("User-Agent", USER_AGENT).build()) }
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun pages(lang: String, titles: List<String>): List<PageMeta> {
        if (titles.isEmpty()) return emptyList()
        val root = get(
            lang,
            "action" to "query", "prop" to "pageprops|categories", "cllimit" to "max", "clshow" to "!hidden",
            "redirects" to "1", "titles" to titles.distinct().take(50).joinToString("|"),
        )
        val q = root["query"]?.jsonObject ?: return emptyList()
        // Follow each requested title through normalisation and redirects to the page it ends on.
        val step = HashMap<String, String>()
        for (key in listOf("normalized", "redirects")) {
            (q[key] as? JsonArray)?.forEach { e ->
                val o = e.jsonObject
                step[o.str("from")] = o.str("to")
            }
        }
        fun resolve(t: String): String {
            var cur = t
            repeat(4) { cur = step[cur] ?: return cur }
            return cur
        }
        val byPage = titles.groupBy(::resolve).mapValues { it.value.toSet() }
        return (q["pages"] as? JsonArray).orEmpty().map { e ->
            val p = e.jsonObject
            val title = p.str("title")
            PageMeta(
                title = title,
                requested = byPage[title].orEmpty(),
                missing = p["missing"]?.jsonPrimitive?.boolean == true || p["invalid"] != null,
                disambiguation = (p["pageprops"] as? JsonObject)?.containsKey("disambiguation") == true,
                categories = (p["categories"] as? JsonArray).orEmpty().map { it.jsonObject.str("title").substringAfter(':') },
            )
        }
    }

    override suspend fun wikitext(lang: String, page: String): String? {
        val root = get(lang, "action" to "parse", "prop" to "wikitext", "redirects" to "1", "page" to page)
        if (root["error"] != null) return null
        return root["parse"]?.jsonObject?.get("wikitext")?.jsonPrimitive?.content
    }

    override suspend fun search(lang: String, query: String, limit: Int): List<String> {
        val root = get(lang, "action" to "query", "list" to "search", "srnamespace" to "0", "srlimit" to "$limit", "srsearch" to query)
        return (root["query"]?.jsonObject?.get("search") as? JsonArray).orEmpty().map { it.jsonObject.str("title") }
    }

    private suspend fun get(lang: String, vararg params: Pair<String, String>): JsonObject = withContext(Dispatchers.IO) {
        val url = "https://$lang.wikiquote.org/w/api.php".toHttpUrl().newBuilder().apply {
            addQueryParameter("format", "json")
            addQueryParameter("formatversion", "2")
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Wikiquote: HTTP ${r.code}")
            json.parseToJsonElement(r.body.string()).jsonObject
        }
    }

    private fun JsonObject.str(key: String) = get(key)?.jsonPrimitive?.content.orEmpty()

    companion object {
        const val USER_AGENT = "Toleo/0.1 (personal Android ebook reader; popular highlights)"
    }
}
