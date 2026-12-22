package io.github.solanachetis.explain.demo

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class) // the virtual clock of runTest
class ConnectTest {
    @Test
    fun `gives the answer of the wallet`() = runTest {
        assertEquals("answer", answerWithin { delay(100_000); "answer" })
    }

    @Test
    fun `an error of the adapter is no answer, not a crash`() = runTest {
        assertNull(answerWithin<String> { throw IOException("Cannot send in CLOSED") })
        assertNull(answerWithin<String> { delay(10); throw IllegalStateException() })
        // A cancellation from inside the adapter is not ours: it is a failure like any other.
        assertNull(answerWithin<String> { throw CancellationException("the adapter's own") })
    }

    @Test
    fun `gives up after 150 seconds, even on a thread no cancellation reaches, and ignores what comes later`() = runTest {
        val late = CompletableDeferred<String>()
        var returned = false
        var answer: String? = "not yet"
        launch {
            answer = answerWithin { withContext(NonCancellable) { late.await() } }
            returned = true
        }
        delay(149_999)
        assertTrue(!returned)
        delay(2)
        assertTrue(returned, "still waiting at $currentTime ms")
        assertNull(answer)

        late.complete("too late")
        advanceUntilIdle()
        assertNull(answer)
    }

    @Test
    fun `our own cancellation is not swallowed`() = runTest {
        var after = false
        val caller = launch {
            answerWithin<String> { awaitCancellation() }
            after = true
            fail("went on after being cancelled")
        }
        runCurrent()
        caller.cancel()
        caller.join()
        assertTrue(caller.isCancelled)
        assertTrue(!after)
    }
}
