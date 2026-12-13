package app.hohe.keyboard.ime.gif

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Minimal GIPHY search client. Blocking calls: run them off the main thread.
 *
 * Privacy: the search words are sent to GIPHY in the request URL. The GIF tab asks the user to
 * opt in before any request is made.
 */
object GiphyClient {
    data class Hit(
        val id: String,
        /** Small static frame, used for the grid thumbnail. */
        val stillUrl: String,
        /** Small animated GIF, saved and inserted when picked. */
        val gifUrl: String,
    )

    private const val SEARCH = "https://api.giphy.com/v1/gifs/search"
    private const val TIMEOUT_MS = 8_000
    private const val MAX_BYTES = 8 * 1024 * 1024

    fun search(
        apiKey: String,
        query: String,
        limit: Int = 24,
    ): List<Hit> {
        val url =
            "$SEARCH?api_key=${enc(apiKey)}&q=${enc(query)}&limit=$limit&rating=g&lang=en"
        val body = String(get(url).toByteArray(), Charsets.UTF_8)
        return parse(body)
    }

    /** Downloads [url] into memory, refusing anything over [MAX_BYTES]. */
    fun fetch(url: String): ByteArray = get(url).toByteArray()

    /** Pulls the thumbnail and GIF URLs out of a GIPHY search response. Unknown entries are skipped. */
    internal fun parse(json: String): List<Hit> {
        val data = JSONObject(json).optJSONArray("data") ?: return emptyList()
        val hits = ArrayList<Hit>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val images = item.optJSONObject("images") ?: continue
            val still = images.optJSONObject("fixed_width_still")?.optString("url").orEmpty()
            val gif = images.optJSONObject("fixed_width")?.optString("url").orEmpty()
            val id = item.optString("id")
            if (id.isEmpty() || still.isEmpty() || gif.isEmpty()) continue
            if (!still.startsWith("https://") || !gif.startsWith("https://")) continue
            hits += Hit(id, still, gif)
        }
        return hits
    }

    private fun get(url: String): ByteArrayOutputStream {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code !in 200..299) throw GiphyException("GIPHY returned HTTP $code")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw GiphyException("response too large")
                }
            }
            return out
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String): String =
        URLEncoder.encode(
            s,
            "UTF-8",
        )

    class GiphyException(
        message: String,
    ) : java.io.IOException(message)
}
