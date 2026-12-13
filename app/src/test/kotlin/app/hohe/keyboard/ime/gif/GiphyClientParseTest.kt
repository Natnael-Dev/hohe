package app.hohe.keyboard.ime.gif

import org.junit.Assert.assertEquals
import org.junit.Test

class GiphyClientParseTest {
    @Test
    fun keepsOnlyEntriesWithIdAndHttpsUrls() {
        val json =
            """
            {"data":[
              {"id":"abc123","images":{
                "fixed_width_still":{"url":"https://media.giphy.com/s.gif"},
                "fixed_width":{"url":"https://media.giphy.com/f.gif"}}},
              {"id":"bad","images":{
                "fixed_width_still":{"url":"http://insecure.example/s.gif"},
                "fixed_width":{"url":"https://media.giphy.com/x.gif"}}},
              {"id":"","images":{"fixed_width_still":{"url":"https://a/s"},"fixed_width":{"url":"https://a/f"}}},
              {"images":{}}
            ],"meta":{"status":200}}
            """.trimIndent()
        val hits = GiphyClient.parse(json)
        assertEquals(listOf(GiphyClient.Hit("abc123", "https://media.giphy.com/s.gif", "https://media.giphy.com/f.gif")), hits)
    }

    @Test
    fun missingDataGivesNoHits() {
        assertEquals(emptyList<GiphyClient.Hit>(), GiphyClient.parse("""{"meta":{"status":401}}"""))
    }
}
