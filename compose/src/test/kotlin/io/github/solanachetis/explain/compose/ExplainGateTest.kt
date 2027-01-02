@file:Suppress("DEPRECATION") // AuthorizationResult.create is the only way to build one in a test
@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.solanachetis.explain.compose

import com.solana.mobilewalletadapter.clientlib.AdapterOperations
import com.solana.mobilewalletadapter.clientlib.TransactionParams
import com.solana.mobilewalletadapter.clientlib.TransactionResult
import com.solana.mobilewalletadapter.clientlib.protocol.JsonRpc20Client.JsonRpc20RemoteException
import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient.AuthorizationResult
import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient.SignAndSendTransactionsResult
import com.solana.mobilewalletadapter.common.ProtocolContract
import com.solana.programs.SystemProgram
import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.Explanation
import io.github.solanachetis.explain.Language
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private val WALLET = SolanaPublicKey(ByteArray(32) { 1 })
private val OTHER = SolanaPublicKey(ByteArray(32) { 2 })
private val THIRD = SolanaPublicKey(ByteArray(32) { 3 })
private val READ = Explanation(emptyList())
private val SENT = SendOutcome.Sent("signature")

class ExplainGateTest {
    private val activity = Any()

    private var now = 0L

    private fun gate(explain: suspend (ByteArray, SolanaPublicKey, Language) -> Explanation = { _, _, _ -> READ }) =
        ExplainGate(explain, EmptyCoroutineContext) { now }

    private fun screen(owner: Any = activity, language: Language = Language.EN) = HostToken(owner, language)

    /** A gate with its host on screen. */
    private fun shownGate(explain: suspend (ByteArray, SolanaPublicKey, Language) -> Explanation = { _, _, _ -> READ }) =
        gate(explain).also { it.attach(screen()) }

    private val ExplainGate.shown: SheetRequest get() = assertNotNull(request.value)

    /** A tap on Continue once it can be pressed. */
    private fun ExplainGate.proceed(request: SheetRequest = shown) {
        now += CONTINUE_DELAY_MILLIS
        choose(request, proceed = true)
    }

    private fun TestScope.ask(gate: ExplainGate) = async { gate.ask { READ } }.also { runCurrent() }

    @Test
    fun `continue resumes with true`() = runTest {
        val gate = shownGate()
        val answer = ask(gate)
        gate.proceed()
        assertTrue(answer.await())
        assertNull(gate.request.value)
    }

    @Test
    fun `cancel resumes with false`() = runTest {
        val gate = shownGate()
        val answer = ask(gate)
        gate.choose(gate.shown, proceed = false)
        assertFalse(answer.await())
        assertNull(gate.request.value)
    }

    @Test
    fun `dismiss counts as cancel`() = runTest {
        val gate = shownGate()
        val answer = ask(gate)
        val request = gate.shown
        gate.choose(request, proceed = false) // what onDismissRequest does
        gate.choose(request, proceed = true)
        assertFalse(answer.await())
    }

    @Test
    fun `a late tap on a closed request does not answer the next one`() = runTest {
        val gate = shownGate()
        val first = ask(gate)
        val old = gate.shown
        gate.choose(old, proceed = false)
        first.await()
        val second = ask(gate)
        assertNotSame(old, gate.shown)
        gate.choose(old, proceed = true)
        runCurrent()
        assertFalse(second.isCompleted)
        gate.choose(gate.shown, proceed = false)
        assertFalse(second.await())
    }

    @Test
    fun `the sheet opens at once and cannot be continued while checking`() = runTest {
        val result = CompletableDeferred<Explanation>()
        val gate = shownGate { _, _, _ -> result.await() }
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { SENT } }
        runCurrent()
        assertNull(gate.shown.explanation.value)
        gate.choose(gate.shown, proceed = true)
        runCurrent()
        assertFalse(outcome.isCompleted)
        result.complete(READ)
        runCurrent()
        assertEquals(READ, gate.shown.explanation.value)
        gate.proceed()
        assertEquals(SENT, outcome.await())
    }

    @Test
    fun `cancel while checking stops the work`() = runTest {
        var stopped = false
        val gate = shownGate { _, _, _ -> try { awaitCancellation() } finally { stopped = true } }
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { error("opened") } }
        runCurrent()
        gate.choose(gate.shown, proceed = false)
        assertEquals(SendOutcome.CancelledByUser, outcome.await())
        assertTrue(stopped)
    }

    @Test
    fun `cancel never opens the wallet`() = runTest {
        val gate = shownGate()
        var opened = false
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { opened = true; SENT } }
        runCurrent()
        gate.choose(gate.shown, proceed = false)
        assertEquals(SendOutcome.CancelledByUser, outcome.await())
        assertFalse(opened)
    }

    @Test
    fun `what is signed is the copy that was explained`() = runTest {
        var explained: ByteArray? = null
        var signed: ByteArray? = null
        val gate = shownGate { bytes, _, _ -> explained = bytes; READ }
        val transaction = byteArrayOf(1, 2, 3)
        val outcome = async { gate.run(transaction, WALLET) { signed = it; SENT } }
        runCurrent()
        transaction[0] = 9
        gate.proceed()
        outcome.await()
        assertTrue(explained === signed)
        assertContentEquals(byteArrayOf(1, 2, 3), signed)
    }

    @Test
    fun `the explanation is asked in the language of the screen`() = runTest {
        var asked: Language? = null
        val gate = gate { _, _, language -> asked = language; READ }
        gate.attach(screen(language = Language.FR))
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { SENT } }
        runCurrent()
        assertEquals(Language.FR, asked)
        outcome.cancel()
    }

    @Test
    fun `a cancelled caller clears the request and never opens the wallet`() = runTest {
        val gate = shownGate()
        var opened = false
        var returned: SendOutcome? = null
        val job = async { returned = gate.run(byteArrayOf(1), WALLET) { opened = true; SENT } }
        runCurrent()
        val request = gate.shown
        job.cancel()
        runCurrent()
        assertNull(gate.request.value)
        gate.choose(request, proceed = true)
        runCurrent()
        assertTrue(job.isCancelled)
        assertNull(returned)
        assertFalse(opened)
    }

    @Test
    fun `a second call waits for the first to finish`() = runTest {
        val gate = shownGate()
        val wallet = CompletableDeferred<SendOutcome>()
        val first = async { gate.run(byteArrayOf(1), WALLET) { wallet.await() } }
        val second = async { gate.run(byteArrayOf(2), WALLET) { SENT } }
        runCurrent()
        val request = gate.shown
        gate.proceed(request)
        runCurrent()
        assertNull(gate.request.value) // the first one is in the wallet: no new sheet yet
        wallet.complete(SENT)
        runCurrent()
        assertNotSame(request, gate.shown)
        gate.choose(gate.shown, proceed = false)
        assertEquals(SENT, first.await())
        assertEquals(SendOutcome.CancelledByUser, second.await())
    }

    @Test
    fun `without a host on screen it fails instead of waiting forever`() = runTest {
        val gate = gate()
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { error("opened") } }
        advanceTimeBy(HOST_WAIT_MILLIS - 1)
        assertFalse(outcome.isCompleted)
        advanceTimeBy(2)
        val failed = assertIs<SendOutcome.Failed>(outcome.await())
        assertTrue("ExplainGateHost" in failed.cause!!.message!!)
        assertNull(gate.request.value)
    }

    @Test
    fun `a host that leaves the screen ends the request`() = runTest {
        val gate = gate()
        val host = screen()
        gate.attach(host)
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { error("opened") } }
        runCurrent()
        gate.detach(host)
        advanceTimeBy(HOST_WAIT_MILLIS + 1)
        assertIs<SendOutcome.Failed>(outcome.await())
    }

    @Test
    fun `the sheet stays when its host comes back in the same activity`() = runTest {
        val gate = gate()
        val host = screen()
        gate.attach(host)
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { SENT } }
        runCurrent()
        gate.detach(host)
        advanceTimeBy(100)
        gate.attach(screen())
        advanceTimeBy(HOST_WAIT_MILLIS * 2)
        gate.proceed()
        assertEquals(SENT, outcome.await())
    }

    @Test
    fun `a recreated activity cancels the request`() = runTest {
        val gate = gate()
        val host = screen()
        gate.attach(host)
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { error("opened") } }
        val queued = async { gate.run(byteArrayOf(2), WALLET) { error("opened") } }
        runCurrent()
        gate.detach(host)
        gate.attach(screen(owner = Any()))
        assertEquals(SendOutcome.CancelledByUser, outcome.await())
        assertEquals(SendOutcome.CancelledByUser, queued.await())
    }

    @Test
    fun `an explanation that throws gives Failed`() = runTest {
        val gate = shownGate { _, _, _ -> error("boom") }
        assertIs<SendOutcome.Failed>(gate.run(byteArrayOf(1), WALLET) { error("opened") })
        assertNull(gate.request.value)
    }

    @Test
    fun `continue is refused for a moment after the explanation appears, cancel is not`() = runTest {
        val gate = shownGate()
        now = 1_000
        val answer = ask(gate)
        now += CONTINUE_DELAY_MILLIS - 1
        gate.choose(gate.shown, proceed = true)
        runCurrent()
        assertFalse(answer.isCompleted)
        now += 1
        gate.choose(gate.shown, proceed = true)
        assertTrue(answer.await())

        val cancelled = ask(gate)
        gate.choose(gate.shown, proceed = false)
        assertFalse(cancelled.await())
    }

    @Test
    fun `an explanation that cancels itself gives Failed instead of checking forever`() = runTest {
        val gate = shownGate { _, _, _ -> throw CancellationException("not the caller") }
        val failed = assertIs<SendOutcome.Failed>(gate.run(byteArrayOf(1), WALLET) { error("opened") })
        assertFalse(failed.mayHaveBeenSent)
        assertNull(gate.request.value)
    }

    @Test
    fun `only the last host shows the sheet`() {
        val gate = gate()
        val first = screen()
        val second = screen()
        gate.attach(first)
        assertTrue(showsSheet(gate.hosts.value, first))
        gate.attach(second)
        assertFalse(showsSheet(gate.hosts.value, first))
        assertTrue(showsSheet(gate.hosts.value, second))
        gate.detach(second)
        assertTrue(showsSheet(gate.hosts.value, first))
        gate.detach(first)
        assertFalse(showsSheet(gate.hosts.value, first))
    }

    // Failed.mayHaveBeenSent

    @Test
    fun `nothing was sent when it fails before the wallet`() = runTest {
        val broken = shownGate { _, _, _ -> error("boom") }
        assertFalse(assertIs<SendOutcome.Failed>(broken.run(byteArrayOf(1), WALLET) { error("opened") }).mayHaveBeenSent)
        val alone = gate()
        assertFalse(assertIs<SendOutcome.Failed>(alone.run(byteArrayOf(1), WALLET) { error("opened") }).mayHaveBeenSent)
    }

    @Test
    fun `it may have been sent when sending throws`() = runTest {
        val gate = shownGate()
        val outcome = async { gate.run(byteArrayOf(1), WALLET) { error("boom") } }
        runCurrent()
        gate.proceed()
        assertTrue(assertIs<SendOutcome.Failed>(outcome.await()).mayHaveBeenSent)
    }

    @Test
    fun `nothing was sent when the adapter fails before the transaction is handed over`() = runTest {
        suspend fun sent(transact: () -> TransactionResult<SendOutcome>) =
            assertIs<SendOutcome.Failed>(sendThroughWallet(byteArrayOf(7), WALLET) { transact() }).mayHaveBeenSent
        assertFalse(sent { TransactionResult.Failure("no", TimeoutException()) })
        assertFalse(sent { throw InterruptedException() })
    }

    @Test
    fun `it may have been sent once the transaction is handed to the wallet`() = runTest {
        suspend fun sent(error: Throwable, swallowed: Boolean): Boolean {
            val wallet = operations(emptyArray(), mutableListOf(), error)
            val outcome = sendThroughWallet(byteArrayOf(7), WALLET) { block ->
                try {
                    TransactionResult.Success(wallet.block(authorized(WALLET)), authorized(WALLET))
                } catch (e: Throwable) {
                    if (!swallowed) throw e
                    TransactionResult.Failure("failed", ExecutionException(e))
                }
            }
            return assertIs<SendOutcome.Failed>(outcome).mayHaveBeenSent
        }
        for (swallowed in listOf(true, false)) {
            assertTrue(sent(IllegalStateException(), swallowed))
            assertTrue(sent(remote(ProtocolContract.ERROR_NOT_SUBMITTED), swallowed))
        }
        assertTrue(assertIs<SendOutcome.Failed>(send(signatures = emptyArray())).mayHaveBeenSent)
    }

    // failureOutcome

    private fun remote(code: Int) = JsonRpc20RemoteException(code, "remote", null)

    @Test
    fun `a refusal in the wallet is recognized through the cause chain`() {
        for (code in listOf(ProtocolContract.ERROR_NOT_SIGNED, ProtocolContract.ERROR_AUTHORIZATION_FAILED)) {
            assertEquals(SendOutcome.DeclinedInWallet, failureOutcome(remote(code), false))
            assertEquals(SendOutcome.DeclinedInWallet, failureOutcome(RuntimeException(ExecutionException(remote(code))), true))
        }
    }

    @Test
    fun `any other error is Failed`() {
        for (error in listOf(remote(ProtocolContract.ERROR_NOT_SUBMITTED), remote(-99), TimeoutException(), null)) {
            assertEquals(SendOutcome.Failed(error, true), failureOutcome(error, true))
            assertEquals(SendOutcome.Failed(error, false), failureOutcome(error, false))
        }
    }

    // sendThroughWallet

    private fun authorized(vararg keys: SolanaPublicKey): AuthorizationResult {
        val accounts = keys.map { AuthorizationResult.create("token", it.bytes, null, null).accounts.single() }
        return AuthorizationResult.create("token", accounts.toTypedArray(), null)
    }

    /** A wallet that answers signAndSendTransactions with [signatures]; [signed] gets what it was given. */
    private fun operations(
        signatures: Array<ByteArray>,
        signed: MutableList<ByteArray>,
        error: Throwable? = null,
        signing: () -> Unit = {},
    ): AdapterOperations =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AdapterOperations::class.java)) { _, method, args ->
            check(method.name == "signAndSendTransactions") { method.name }
            @Suppress("UNCHECKED_CAST")
            signed.addAll(args[0] as Array<ByteArray>)
            check(args[1] is TransactionParams)
            signing()
            if (error != null) throw error
            SignAndSendTransactionsResult(signatures)
        } as AdapterOperations

    private suspend fun send(
        accounts: AuthorizationResult = authorized(WALLET),
        signatures: Array<ByteArray> = arrayOf(ByteArray(64)),
        signed: MutableList<ByteArray> = mutableListOf(),
        transaction: ByteArray = byteArrayOf(7),
        after: () -> Unit = {},
    ): SendOutcome = sendThroughWallet(transaction, WALLET) { block ->
        val outcome = operations(signatures, signed).block(accounts)
        after()
        TransactionResult.Success(outcome, accounts)
    }

    @Test
    fun `sends and returns the base58 signature`() = runTest {
        val signed = mutableListOf<ByteArray>()
        // 64 zero bytes are 64 times "1" in base58
        assertEquals(SendOutcome.Sent("1".repeat(64)), send(signed = signed))
        assertContentEquals(byteArrayOf(7), signed.single())
    }

    @Test
    fun `a signature of another size is not called missing, and the transaction may have been sent`() = runTest {
        suspend fun cause(vararg signatures: ByteArray): String? {
            val failed = assertIs<SendOutcome.Failed>(send(signatures = arrayOf(*signatures)))
            assertTrue(failed.mayHaveBeenSent)
            return failed.cause?.message
        }
        // 2420 bytes: ML-DSA-44, a post-quantum signature
        for (size in listOf(1, 63, 65, 2420)) {
            assertEquals(
                "The wallet returned a signature of $size bytes, not 64: it cannot be looked up.",
                cause(ByteArray(size)),
            )
        }
        assertEquals("The wallet returned no signature.", cause())
        assertEquals("The wallet returned no signature.", cause(ByteArray(0)))
    }

    @Test
    fun `the wallet account can be any of the authorized ones`() = runTest {
        assertIs<SendOutcome.Sent>(send(accounts = authorized(OTHER, WALLET)))
    }

    @Test
    fun `another account signs nothing`() = runTest {
        val signed = mutableListOf<ByteArray>()
        assertEquals(SendOutcome.WalletMismatch, send(accounts = authorized(OTHER), signed = signed))
        assertTrue(signed.isEmpty())
    }

    /** A transaction that [payer] pays for, and that [signer] signs too. */
    private fun transaction(payer: SolanaPublicKey, signer: SolanaPublicKey = payer, to: SolanaPublicKey = THIRD) =
        LegacyTransaction.compile(payer, THIRD, listOf(SystemProgram.transfer(signer, to, 500_000_000_000)))

    /** The sheet only told what happens to [WALLET], and the wallet app would sign for both. */
    @Test
    fun `another account of the user that pays or signs ends before the wallet gets the transaction`() = runTest {
        val cases = listOf(
            transaction(OTHER), transaction(WALLET, signer = OTHER), transaction(OTHER, signer = WALLET),
        )
        for ((i, transaction) in cases.withIndex()) for (accounts in listOf(authorized(WALLET, OTHER), authorized(OTHER, WALLET))) {
            val signed = mutableListOf<ByteArray>()
            assertEquals(SendOutcome.WalletMismatch, send(accounts, signed = signed, transaction = transaction), "case $i")
            assertTrue(signed.isEmpty(), "case $i")
        }
    }

    @Test
    fun `another account that does not sign, or a signer that is not the user's, changes nothing`() = runTest {
        val cases = listOf(
            authorized(WALLET, OTHER) to transaction(WALLET),
            authorized(WALLET, OTHER) to transaction(WALLET, to = OTHER),
            authorized(WALLET) to transaction(WALLET, signer = OTHER),
            authorized(WALLET) to transaction(OTHER, signer = WALLET),
            authorized(WALLET, OTHER) to byteArrayOf(7), // cannot be read, which the sheet said
        )
        for ((i, case) in cases.withIndex()) {
            val signed = mutableListOf<ByteArray>()
            assertIs<SendOutcome.Sent>(send(case.first, signed = signed, transaction = case.second), "case $i")
            assertContentEquals(case.second, signed.single())
        }
    }

    @Test
    fun `no signature is Failed`() = runTest {
        assertIs<SendOutcome.Failed>(send(signatures = emptyArray()))
        assertIs<SendOutcome.Failed>(send(signatures = arrayOf(ByteArray(0))))
    }

    @Test
    fun `an error after the wallet answered does not lose the signature`() = runTest {
        assertIs<SendOutcome.Sent>(send(after = { throw TimeoutException("closing") }))
    }

    @Test
    fun `no wallet and failures are mapped`() = runTest {
        suspend fun answer(result: TransactionResult<SendOutcome>) = sendThroughWallet(byteArrayOf(7), WALLET) { result }
        assertEquals(SendOutcome.NoWalletFound, answer(TransactionResult.NoWalletFound("none")))
        val declined = ExecutionException(remote(ProtocolContract.ERROR_NOT_SIGNED))
        assertEquals(SendOutcome.DeclinedInWallet, answer(TransactionResult.Failure("no", declined)))
    }

    @Test
    fun `whatever transact throws is an outcome`() = runTest {
        for (error in listOf(InterruptedException(), AssertionError(), CancellationException("not the caller"))) {
            assertEquals(SendOutcome.Failed(error, false), sendThroughWallet(byteArrayOf(7), WALLET) { throw error })
        }
    }

    @Test
    fun `a cancellation of the caller that the adapter swallowed is rethrown`() = runTest {
        var returned: SendOutcome? = null
        val job = async {
            returned = sendThroughWallet(byteArrayOf(7), WALLET) {
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    TransactionResult.Failure("Request was cancelled", e)
                }
            }
        }
        runCurrent()
        job.cancel()
        runCurrent()
        assertTrue(job.isCompleted)
        assertNull(returned)
    }

    // The hand-over always ends. Two bugs of the adapter block a real thread for good, out of reach of a cancellation.

    private val testEnd = CountDownLatch(1)

    /** So that no blocked thread outlives its test. */
    @AfterTest
    fun releaseThreads() = testEnd.countDown()

    private val stuck = CountDownLatch(1)

    /** Real seconds, while the limits are on the test's clock: long enough to be for good, yet a broken gate fails. */
    private fun CountDownLatch.hold(): Boolean = await(5, TimeUnit.SECONDS)

    private fun getStuck() {
        stuck.countDown()
        testEnd.hold()
    }

    private fun CountDownLatch.reached() = assertTrue(hold(), "never reached")

    /** An adapter that does its work on another thread, like the real one, and does what it is told at each step. */
    private inner class ThreadedAdapter(
        private val authorizing: () -> Unit = {},
        private val signing: () -> Unit = {},
        private val closing: () -> Unit = {},
    ) {
        /** What the wallet was given. */
        val signed = CopyOnWriteArrayList<ByteArray>()
        val closed = CountDownLatch(1)

        suspend fun transact(
            block: suspend AdapterOperations.(AuthorizationResult) -> SendOutcome,
        ): TransactionResult<SendOutcome> = withContext(Dispatchers.IO) {
            try {
                authorizing()
                val outcome = operations(arrayOf(ByteArray(64)), signed, signing = signing).block(authorized(WALLET))
                closing()
                TransactionResult.Success(outcome, authorized(WALLET))
            } finally {
                closed.countDown()
            }
        }

        suspend fun send() = sendThroughWallet(byteArrayOf(7), WALLET, ::transact)
    }

    private fun stuckTest(body: suspend TestScope.() -> Unit) = runTest(timeout = 10.seconds, testBody = body)

    @Test
    fun `a wallet that never authorizes gives Failed at the limit, and nothing was sent`() = stuckTest {
        val outcome = async { ThreadedAdapter(authorizing = ::getStuck).send() }
        runCurrent()
        advanceTimeBy(HAND_OVER_LIMIT_MILLIS - 1)
        assertFalse(outcome.isCompleted)
        advanceTimeBy(2)
        assertTrue(outcome.isCompleted)
        assertFalse(assertIs<SendOutcome.Failed>(outcome.await()).mayHaveBeenSent)
    }

    @Test
    fun `a wallet silent once it has the transaction gives Failed at the limit, maybe sent`() = stuckTest {
        val adapter = ThreadedAdapter(signing = ::getStuck)
        val outcome = async { adapter.send() }
        runCurrent()
        stuck.reached()
        advanceTimeBy(HAND_OVER_LIMIT_MILLIS - 1)
        assertFalse(outcome.isCompleted)
        advanceTimeBy(2)
        assertTrue(outcome.isCompleted)
        assertTrue(assertIs<SendOutcome.Failed>(outcome.await()).mayHaveBeenSent)
        assertEquals(1, adapter.signed.size)
    }

    @Test
    fun `an authorization that comes after the limit does not give the transaction to the wallet`() = stuckTest {
        val authorized = CountDownLatch(1)
        val adapter = ThreadedAdapter(authorizing = { stuck.countDown(); authorized.hold() })
        launch { stuck.reached() } // the test's clock waits for the adapter's thread, then jumps to the limit
        // Called from the test itself, still active afterwards as an app is: only the gate keeps the transaction back.
        assertFalse(assertIs<SendOutcome.Failed>(adapter.send()).mayHaveBeenSent)
        authorized.countDown()
        adapter.closed.reached()
        assertTrue(adapter.signed.isEmpty())
    }

    /** Two threads in step, with nothing but the two calls: close enough to catch a check followed by a write. */
    @Test
    fun `a hand-over begins or is closed, never both`() {
        val handOvers = List(200_000) { HandOver() }
        val rounds = List(2) { AtomicInteger(-1) }
        fun inStep(me: Int, call: (HandOver) -> Boolean) = BooleanArray(handOvers.size) { i ->
            rounds[me].set(i)
            while (rounds[1 - me].get() < i) Thread.onSpinWait()
            call(handOvers[i])
        }
        var begun = BooleanArray(0)
        val adapter = thread { begun = inStep(0) { it.begin() } }
        val handedOver = inStep(1) { it.close() }
        adapter.join()
        assertContentEquals(begun, handedOver)
        assertTrue(true in begun && false in begun, "no race")
    }

    /** The limit on one thread, the authorization on another, sometimes one first and sometimes the other. */
    @Test
    fun `what Failed says of the transaction is true however close the authorization and the limit are`() {
        var given = 0
        var kept = 0
        repeat(3_000) { i ->
            stuckTest {
                val start = CyclicBarrier(2)
                val lead = (i % 101 - 50) * 4_000L // up to 0.2 ms, for one side or the other
                fun go(late: Long) {
                    start.await(10, TimeUnit.SECONDS)
                    val from = System.nanoTime()
                    while (System.nanoTime() - from < late) Thread.onSpinWait()
                }
                val adapter = ThreadedAdapter(authorizing = { go(lead) })
                val returned = CompletableDeferred<SendOutcome>()
                val caller = launch {
                    returned.complete(adapter.send())
                    awaitCancellation() // still active, as in a real app: only the gate keeps the transaction back
                }
                runCurrent()
                go(-lead)
                advanceTimeBy(HAND_OVER_LIMIT_MILLIS + 1)
                val outcome = returned.await()
                adapter.closed.reached()
                val sent = outcome !is SendOutcome.Failed || outcome.mayHaveBeenSent
                assertEquals(if (sent) 1 else 0, adapter.signed.size, "round $i: $outcome")
                if (sent) given++ else kept++
                caller.cancel()
            }
        }
        assertTrue(given > 0 && kept > 0, "no race: given $given times, kept back $kept times")
    }

    @Test
    fun `a signature is returned soon when the adapter is stuck closing`() = stuckTest {
        val outcome = async { ThreadedAdapter(closing = ::getStuck).send() }
        runCurrent()
        stuck.reached()
        advanceTimeBy(CLOSING_LIMIT_MILLIS - 1)
        assertFalse(outcome.isCompleted)
        advanceTimeBy(2)
        assertTrue(outcome.isCompleted)
        assertIs<SendOutcome.Sent>(outcome.await())
    }

    @Test
    fun `a signature known just before the limit wins over it`() = stuckTest {
        val authorized = CountDownLatch(1)
        val outcome = async { ThreadedAdapter(authorizing = { authorized.hold() }, closing = ::getStuck).send() }
        runCurrent()
        advanceTimeBy(HAND_OVER_LIMIT_MILLIS - 1)
        authorized.countDown()
        stuck.reached()
        advanceTimeBy(2)
        assertTrue(outcome.isCompleted)
        assertIs<SendOutcome.Sent>(outcome.await())
    }

    @Test
    fun `the next call works after one that got stuck`() = stuckTest {
        val gate = shownGate()
        val first = async { gate.run(byteArrayOf(1), WALLET) { ThreadedAdapter(authorizing = ::getStuck).send() } }
        val next = ThreadedAdapter()
        val second = async { gate.run(byteArrayOf(2), WALLET) { next.send() } }
        runCurrent()
        gate.proceed()
        advanceTimeBy(HAND_OVER_LIMIT_MILLIS - 1)
        assertNull(gate.request.value)
        advanceTimeBy(2)
        assertTrue(first.isCompleted)
        gate.proceed()
        runCurrent()
        next.closed.reached() // or the test's clock could jump to the limit before it answers
        assertIs<SendOutcome.Failed>(first.await())
        assertIs<SendOutcome.Sent>(second.await())
    }

    /** The caller is cancelled while [adapter] is stuck: after [wait] it ends as cancelled and the next call begins. */
    private fun cancelledWhileStuck(adapter: ThreadedAdapter, wait: Long) = stuckTest {
        val gate = shownGate()
        var returned: SendOutcome? = null
        val first = launch { returned = gate.run(byteArrayOf(1), WALLET) { adapter.send() } }
        val second = async { gate.run(byteArrayOf(2), WALLET) { SENT } }
        runCurrent()
        gate.proceed()
        runCurrent()
        stuck.reached()
        first.cancel()
        advanceTimeBy(wait - 1)
        assertNull(gate.request.value) // the wallet may still be open
        advanceTimeBy(2)
        assertTrue(first.isCompleted)
        assertNull(returned)
        gate.proceed()
        assertEquals(SENT, second.await())
    }

    @Test
    fun `a caller cancelled while the wallet authorizes frees its turn at the limit, and hands nothing over later`() {
        val adapter = ThreadedAdapter(authorizing = ::getStuck)
        cancelledWhileStuck(adapter, HAND_OVER_LIMIT_MILLIS)
        testEnd.countDown() // the wallet authorizes at last
        adapter.closed.reached()
        assertTrue(adapter.signed.isEmpty())
    }

    @Test
    fun `a caller cancelled while the wallet signs frees its turn at the limit`() =
        cancelledWhileStuck(ThreadedAdapter(signing = ::getStuck), HAND_OVER_LIMIT_MILLIS)

    @Test
    fun `a caller cancelled while the adapter closes frees its turn soon`() =
        cancelledWhileStuck(ThreadedAdapter(closing = ::getStuck), CLOSING_LIMIT_MILLIS)

    @Test
    fun `a cancelled caller hands nothing over when the wallet authorizes, then the next call starts`() = stuckTest {
        val gate = shownGate()
        val authorized = CountDownLatch(1)
        val adapter = ThreadedAdapter(authorizing = { authorized.hold() })
        val first = launch { gate.run(byteArrayOf(1), WALLET) { adapter.send() } }
        val second = async { gate.run(byteArrayOf(2), WALLET) { SENT } }
        runCurrent()
        gate.proceed()
        runCurrent()
        first.cancel()
        authorized.countDown() // at once: the cancellation has not been dispatched yet
        adapter.closed.reached()
        first.join()
        assertTrue(adapter.signed.isEmpty())
        runCurrent()
        gate.proceed()
        assertEquals(SENT, second.await())
    }

    @Test
    fun `a caller that is already cancelled does not open the wallet`() = runTest {
        var opened = false
        launch {
            currentCoroutineContext().cancel()
            sendThroughWallet(byteArrayOf(7), WALLET) {
                opened = true
                TransactionResult.NoWalletFound("none")
            }
        }.join()
        assertFalse(opened)
    }

    @Test
    fun `transact starts at once, on the caller's thread and dispatcher`() = runTest {
        var started: Pair<Thread, ContinuationInterceptor?>? = null
        launch(start = CoroutineStart.UNDISPATCHED) {
            sendThroughWallet(byteArrayOf(7), WALLET) {
                started = Thread.currentThread() to currentCoroutineContext()[ContinuationInterceptor]
                TransactionResult.NoWalletFound("none")
            }
        }
        assertEquals(Thread.currentThread() to currentCoroutineContext()[ContinuationInterceptor], started)
    }
}
