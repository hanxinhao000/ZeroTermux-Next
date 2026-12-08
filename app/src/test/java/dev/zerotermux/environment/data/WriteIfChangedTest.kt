package dev.zerotermux.environment.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WriteIfChangedTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun concurrentWritersNeverLoseEachOthersTemporaryFile() {
        // Launches write the same bind files at once (plugin info rows start together). With a
        // shared temporary name one writer renamed the other's file away and it failed.
        val target = temp.newFolder("sysdata").resolve("stat")
        val contents = (0 until 8).map { "writer-$it\n".repeat(200) }
        val pool = Executors.newFixedThreadPool(contents.size)
        val start = CountDownLatch(1)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        contents.forEach { content ->
            pool.execute {
                start.await()
                repeat(200) {
                    try {
                        writeIfChanged(target, content)
                    } catch (e: Throwable) {
                        failures += e
                    }
                }
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))

        assertEquals(emptyList<Throwable>(), failures.toList())
        assertTrue(target.readText() in contents)
        // Nothing but the target is left behind.
        assertEquals(listOf("stat"), target.parentFile!!.list()!!.toList())
    }
}
