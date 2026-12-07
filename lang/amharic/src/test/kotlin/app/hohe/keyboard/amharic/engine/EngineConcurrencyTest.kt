package app.hohe.keyboard.amharic.engine

import app.hohe.keyboard.core.engine.SuggestRequest
import app.hohe.keyboard.core.engine.UserDataSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The input thread may compute slot 0 while the engine thread runs `suggest` on the same engine
 * (InputController.primaryFor). Concurrent calls must give exactly the single-threaded results.
 */
class EngineConcurrencyTest {
    private val inputs =
        listOf("selam", "sel", "melkam", "endet", "amesegnalehu", "betam", "yelem", "tenastilign", "ewedihalehu", "konjo")

    @Test
    fun concurrentSuggestMatchesSingleThreaded() {
        val engine = HoheAmharicEngine(TestDicts.assetDict() ?: TestDicts.dict())
        val user = UserDataSnapshot.EMPTY

        fun run(s: String) = engine.suggest(SuggestRequest(0, s, maxResults = 12), user).candidates.map { it.text }
        val expected = inputs.associateWith { run(it) }

        val threads = 4
        val rounds = 300
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val mismatches = java.util.concurrent.ConcurrentLinkedQueue<String>()
        try {
            val futures =
                (0 until threads).map { t ->
                    pool.submit {
                        start.await()
                        repeat(rounds) { r ->
                            // threads walk the inputs in different orders so different words overlap
                            val s = inputs[(r * (t + 1) + t) % inputs.size]
                            val got = run(s)
                            if (got != expected.getValue(s)) mismatches.add("$s: $got")
                        }
                    }
                }
            start.countDown()
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals("concurrent results differ: ${mismatches.take(5)}", 0, mismatches.size)
    }
}
