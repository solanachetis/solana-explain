package io.github.solanachetis.explain.compose

import androidx.compose.runtime.Composable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.AdapterOperations
import com.solana.mobilewalletadapter.clientlib.MobileWalletAdapter
import com.solana.mobilewalletadapter.clientlib.TransactionResult
import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient.AuthorizationResult
import com.solana.mobilewalletadapter.common.util.Base58
import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.Explanation
import io.github.solanachetis.explain.Language
import io.github.solanachetis.explain.TransactionExplainer
import io.github.solanachetis.explain.read.TransactionReader
import io.github.solanachetis.explain.simulation.OnlineExplainer
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long a request waits while no [ExplainGateHost] is on screen. Far more than a screen takes to appear. */
internal const val HOST_WAIT_MILLIS = 5_000L

/**
 * How long Continue stays off once the explanation is there, so that a second tap on the app's own button, which often
 * sits where Continue appears, cannot go on to the wallet unread.
 */
internal const val CONTINUE_DELAY_MILLIS = 700L

/**
 * How long the wallet adapter may take after Continue. More than the longest honest wait with its default timeout: 30 s
 * to connect, 90 s to authorize, 90 s to sign and 10 s to close. Without this limit two bugs of version 2.1.1 can make
 * it wait for good: its 10 s limits never end (NotifyingCompletableFuture takes nanoseconds for milliseconds), and its
 * JSON-RPC client and its websocket can wait for each other's lock when the wallet closes as a request is sent.
 */
internal const val HAND_OVER_LIMIT_MILLIS = 240_000L

/** How long the adapter may take to close once the wallet has answered: the time it means to allow itself. */
internal const val CLOSING_LIMIT_MILLIS = 10_000L

/**
 * An Ed25519 signature, the only kind the network accepts today and the only one that can be looked up on the chain. The
 * other kinds proposed are larger, and the first signature may then not identify the transaction anymore:
 * https://github.com/solana-foundation/solana-improvement-documents/blob/main/proposals/0759-typed-transaction-signers.md
 */
private const val SIGNATURE_BYTES = 64

/** An [ExplainGateHost] on screen: [owner] is its activity, [language] the one its texts are in. */
internal class HostToken(val owner: Any, val language: Language)

/** One transaction waiting for the person's choice. A choice is made on this object, so it cannot reach another one. */
internal class SheetRequest {
    /** Null while checking. Set once. */
    val explanation = MutableStateFlow<Explanation?>(null)
    val choice = CompletableDeferred<Boolean>()

    /** When [explanation] was set, on the gate's clock. */
    var readyAt = 0L
}

/** Of several hosts of one gate, only the last one to come on screen shows the sheet. */
internal fun showsSheet(hosts: List<HostToken>, host: HostToken): Boolean = hosts.lastOrNull() === host

/**
 * Shows what a transaction does and lets the person cancel or go on to their wallet. Get one with
 * [rememberExplainGate], put [ExplainGateHost] on the same screen, and call [signAndSend] where you would have called
 * Mobile Wallet Adapter.
 *
 * You bring three things: the `sender`, created in your activity's `onCreate`; the `adapter`, your app's
 * [MobileWalletAdapter]; and the `wallet`, the account the wallet app authorized when you connected to it.
 *
 * ```
 * class PayViewModel : ViewModel() {
 *     // Set it to the same network as the gate's rpcUrl.
 *     private val adapter = MobileWalletAdapter(
 *         ConnectionIdentity(Uri.parse("https://example.com"), Uri.parse("favicon.ico"), "My app"),
 *     ).apply { blockchain = Solana.Devnet }
 *
 *     // The account the wallet authorized.
 *     private var wallet: SolanaPublicKey? = null
 *
 *     fun connect(sender: ActivityResultSender) = viewModelScope.launch {
 *         // transact can wait forever (a wallet library bug) and withTimeout does not stop it: see the README.
 *         val result = try {
 *             adapter.transact(sender) { auth -> SolanaPublicKey(auth.accounts.first().publicKey) }
 *         } catch (e: CancellationException) {
 *             throw e
 *         } catch (e: Exception) {
 *             return@launch // the adapter lets some errors out, a lost connection for one: not connected
 *         }
 *         if (result is TransactionResult.Success) wallet = result.payload
 *     }
 *
 *     fun pay(gate: ExplainGate, sender: ActivityResultSender, transaction: ByteArray) = viewModelScope.launch {
 *         val account = wallet ?: return@launch
 *         when (val outcome = gate.signAndSend(adapter, sender, transaction, account)) {
 *             is SendOutcome.Sent -> Unit // not confirmed yet: look up outcome.signature on the chain
 *             is SendOutcome.Failed -> if (outcome.mayHaveBeenSent) {
 *                 Unit // check the chain before anything else, or it could be paid twice
 *             } else {
 *                 Unit // the wallet never got it: offer to try again
 *             }
 *             else -> Unit // cancelled, declined, no wallet, or another account
 *         }
 *     }
 * }
 *
 * class MainActivity : ComponentActivity() {
 *     private val viewModel: PayViewModel by viewModels()
 *
 *     override fun onCreate(savedInstanceState: Bundle?) {
 *         super.onCreate(savedInstanceState)
 *         val sender = ActivityResultSender(this) // here: it must exist before the activity starts
 *         setContent {
 *             val gate = rememberExplainGate(rpcUrl = "https://api.devnet.solana.com")
 *             ExplainGateHost(gate)
 *             Column(Modifier.safeDrawingPadding()) { // or the first button is under the status bar
 *                 // Press Connect first: Pay does nothing until the wallet has authorized an account.
 *                 Button(onClick = { viewModel.connect(sender) }) { Text("Connect") }
 *                 Button(onClick = { viewModel.pay(gate, sender, transactionToSign()) }) { Text("Pay") }
 *             }
 *         }
 *     }
 *
 *     private fun transactionToSign(): ByteArray = TODO("A whole transaction, from your server or built with web3-solana")
 * }
 * ```
 *
 * If the activity is recreated while a request is waiting (rotation, theme or language change), the request ends with
 * [SendOutcome.CancelledByUser]: the [ActivityResultSender] of the old activity could not open the wallet anymore.
 */
public class ExplainGate internal constructor(
    private val explain: suspend (ByteArray, SolanaPublicKey, Language) -> Explanation,
    /** Where [explain] runs: reading a crafted transaction can take tens of milliseconds. */
    private val worker: CoroutineContext = Dispatchers.Default,
    /** Milliseconds that only go forward. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val turn = Mutex()
    private val pending = MutableStateFlow<SheetRequest?>(null)
    private val onScreen = MutableStateFlow<List<HostToken>>(emptyList())

    /** The request whose sheet is to be shown. */
    internal val request: StateFlow<SheetRequest?> get() = pending

    /** The hosts on screen. The last one shows the sheet, so that it never appears twice. */
    internal val hosts: StateFlow<List<HostToken>> get() = onScreen

    /**
     * Explains [transaction] on the sheet, and only if the person chooses to continue, asks the wallet to sign and
     * send it. Call it from the main thread's scope of a ViewModel.
     *
     * [transaction] is a **whole transaction** (with its signature slots, even empty), not message bytes. A copy is
     * taken at once: what is signed is what was explained. [wallet] is the account expected to sign, as authorized by
     * the wallet app: the sheet tells what happens to that one. If another account the wallet app authorized pays the
     * fee or signs too, the result is [SendOutcome.WalletMismatch]. [adapter] must be set to the same network
     * (`blockchain`) as the gate's `rpcUrl`: its default is devnet.
     *
     * [ExplainGateHost] must be on screen with this gate, otherwise no sheet can show: after about 5 seconds without
     * one, this returns [SendOutcome.Failed] with an [IllegalStateException], and the wallet is not opened.
     *
     * A call made while another is pending waits for it to finish, then shows its own sheet.
     *
     * Continue only works once the explanation has been on screen for a moment (0.7 s), so that a double tap on the
     * app's own button does not go through unread.
     *
     * Once the person has chosen to continue, it returns within 4 minutes, even if the wallet never answers or
     * [adapter] was set to wait longer. That gives [SendOutcome.Failed], whose `mayHaveBeenSent` says whether the
     * wallet had been given the transaction. If it had not, it never will be, however late it answers.
     *
     * It never throws, except to stay cancelled: if the calling coroutine is cancelled, the sheet closes. A
     * cancellation while the wallet is already open does not undo anything there: the transaction may still be sent,
     * and a new call waits until the wallet has answered or timed out before showing its sheet.
     */
    public suspend fun signAndSend(
        adapter: MobileWalletAdapter,
        sender: ActivityResultSender,
        transaction: ByteArray,
        wallet: SolanaPublicKey,
    ): SendOutcome = run(transaction, wallet) { bytes ->
        sendThroughWallet(bytes, wallet) { block -> adapter.transact(sender, block = block) }
    }

    /** [signAndSend] without the wallet adapter: [send] is only called if the person chose to continue. */
    internal suspend fun run(
        transaction: ByteArray,
        wallet: SolanaPublicKey,
        send: suspend (ByteArray) -> SendOutcome,
    ): SendOutcome {
        val bytes = transaction.copyOf()
        val owner = onScreen.value.lastOrNull()?.owner
        var sending = false
        return try {
            turn.withLock {
                if (ask(owner) { language -> explain(bytes, wallet, language) }) {
                    sending = true
                    send(bytes)
                } else {
                    SendOutcome.CancelledByUser
                }
            }
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            SendOutcome.Failed(e, mayHaveBeenSent = sending)
        }
    }

    /**
     * Opens the sheet, fills it with what [explain] returns, and waits for the choice: true to continue.
     * [ownerAtCall] is the activity the caller's sender belongs to, if a host was on screen then.
     */
    internal suspend fun ask(
        ownerAtCall: Any? = null,
        explain: suspend (Language) -> Explanation,
    ): Boolean = coroutineScope {
        val shown = SheetRequest()
        pending.value = shown
        val watch = launch {
            var owner = ownerAtCall
            onScreen.collectLatest { current ->
                val host = current.lastOrNull()
                when {
                    host == null -> {
                        delay(HOST_WAIT_MILLIS)
                        shown.choice.completeExceptionally(
                            IllegalStateException("No ExplainGateHost for this gate is on screen: the sheet cannot show."),
                        )
                    }
                    owner != null && host.owner !== owner -> shown.choice.complete(false)
                    else -> owner = host.owner
                }
            }
        }
        val work = launch {
            val language = onScreen.first { it.isNotEmpty() }.last().language
            try {
                val explanation = withContext(worker) { explain(language) }
                shown.readyAt = clock()
                shown.explanation.value = explanation
            } catch (e: CancellationException) {
                // Ours if the request is closing. Otherwise it would leave the sheet on "Checking…" for good.
                ensureActive()
                shown.choice.completeExceptionally(IllegalStateException("The explanation was cancelled.", e))
            }
        }
        try {
            shown.choice.await()
        } finally {
            watch.cancel()
            work.cancel()
            pending.compareAndSet(shown, null)
        }
    }

    /**
     * The person's choice on [request]. Nothing happens if it is already closed, or to continue while checking or
     * within [CONTINUE_DELAY_MILLIS] of the explanation appearing.
     */
    internal fun choose(request: SheetRequest, proceed: Boolean) {
        if (proceed && (request.explanation.value == null || clock() - request.readyAt < CONTINUE_DELAY_MILLIS)) return
        request.choice.complete(proceed)
    }

    internal fun attach(host: HostToken) {
        onScreen.update { it + host }
    }

    internal fun detach(host: HostToken) {
        onScreen.update { it - host }
    }
}

/** Whether the wallet is given the transaction. Decided once, by whoever comes first, on whatever thread. */
internal class HandOver {
    private enum class State { OPEN, DONE, CLOSED }

    private val state = AtomicReference(State.OPEN)

    /** True if the transaction may be handed over now. Never true again, nor after [close]. */
    fun begin(): Boolean = state.compareAndSet(State.OPEN, State.DONE)

    /** From now on the transaction is not handed over anymore. Returns whether it had been. */
    fun close(): Boolean {
        state.compareAndSet(State.OPEN, State.CLOSED)
        return state.get() == State.DONE
    }
}

/**
 * Whether signing [transaction] with [accounts], those the wallet app authorized, is what the sheet explained for
 * [wallet]: it is one of them, and no other one pays or signs, since nothing was told about what that one gives away.
 * Of a transaction that cannot be read, the signers are not known: the sheet said that it cannot be read, and the
 * person chose to go on.
 */
private fun signsAsExplained(transaction: ByteArray, wallet: SolanaPublicKey, accounts: List<ByteArray>): Boolean {
    val (explained, others) = accounts.partition { it.contentEquals(wallet.bytes) }
    val signers = runCatching { TransactionReader.read(transaction).signers }.getOrDefault(emptyList())
    return explained.isNotEmpty() && signers.none { signer -> others.any { it.contentEquals(signer.bytes) } }
}

/** Why the answer of the wallet cannot be looked up on the chain, when [signature] is not one of [SIGNATURE_BYTES]. */
private fun unusable(signature: ByteArray?) = IllegalStateException(
    if (signature == null || signature.isEmpty()) {
        "The wallet returned no signature."
    } else {
        "The wallet returned a signature of ${signature.size} bytes, not $SIGNATURE_BYTES: it cannot be looked up."
    },
)

/**
 * Has the wallet sign and send [transaction], if it authorizes [wallet] and no other account that has to sign it:
 * see [signsAsExplained]. [transact] is the adapter's.
 *
 * The adapter can block a thread for good, where no cancellation reaches it: see [HAND_OVER_LIMIT_MILLIS]. So it runs
 * beside the caller, which walks away from it at the limit. It may still go on then, but [HandOver] is closed.
 */
internal suspend fun sendThroughWallet(
    transaction: ByteArray,
    wallet: SolanaPublicKey,
    transact: suspend (suspend AdapterOperations.(AuthorizationResult) -> SendOutcome) -> TransactionResult<SendOutcome>,
): SendOutcome {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    val handOver = HandOver()
    // The first answer stays: the adapter can still fail while closing, after a transaction was sent.
    val answer = CompletableDeferred<SendOutcome>()
    // On the caller's thread and dispatcher, but not its child: a caller cannot end before its children.
    val attempt = CoroutineScope(caller.minusKey(Job)).launch(start = CoroutineStart.UNDISPATCHED) {
        val result = runCatching {
            transact { authorization ->
                val outcome = if (!signsAsExplained(transaction, wallet, authorization.accounts.map { it.publicKey })) {
                    SendOutcome.WalletMismatch
                } else {
                    // The only way to the wallet: not once this gave up or was cancelled, however late it authorizes.
                    if (!caller.isActive || !handOver.begin()) throw CancellationException("Too late to hand it over.")
                    val signature = signAndSendTransactions(arrayOf(transaction)).signatures.firstOrNull()
                    if (signature?.size == SIGNATURE_BYTES) {
                        SendOutcome.Sent(Base58.encode(signature))
                    } else {
                        SendOutcome.Failed(unusable(signature), mayHaveBeenSent = true)
                    }
                }
                answer.complete(outcome)
                outcome
            }
        }
        val handedOver = handOver.close()
        val outcome = when (val end = result.getOrNull()) {
            is TransactionResult.Success -> end.payload
            is TransactionResult.NoWalletFound -> SendOutcome.NoWalletFound
            is TransactionResult.Failure -> failureOutcome(end.e, handedOver)
            null -> failureOutcome(result.exceptionOrNull(), handedOver)
        }
        answer.complete(outcome)
    }
    // Throws at the end if the caller was cancelled: it gets its cancellation, not an outcome.
    coroutineScope {
        // A cancelled caller stops what can be stopped, then waits all the same: the wallet may still be open.
        val stop = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                attempt.cancel()
            }
        }
        withContext(NonCancellable) {
            withTimeoutOrNull(HAND_OVER_LIMIT_MILLIS) {
                answer.await()
                withTimeoutOrNull(CLOSING_LIMIT_MILLIS) { attempt.join() }
            }
        }
        val handedOver = handOver.close()
        answer.complete(SendOutcome.Failed(TimeoutException("The wallet did not answer in time."), handedOver))
        stop.cancel()
    }
    return answer.await()
}

internal class ExplainGateViewModel(rpcUrl: String?) : ViewModel() {
    val gate: ExplainGate = if (rpcUrl == null) {
        ExplainGate({ transaction, wallet, language -> TransactionExplainer.explain(transaction, wallet, language) })
    } else {
        val online = OnlineExplainer(rpcUrl)
        ExplainGate({ transaction, wallet, language -> online.explainAndSimulate(transaction, wallet, language) })
    }
}

/**
 * The [ExplainGate] of this screen. It is held by a ViewModel, so it survives rotation.
 *
 * With [rpcUrl], the transaction is also simulated on that server: changes of balance and more findings. Without, it
 * is only read, with no network. The server must be **on the same network** as the wallet adapter (devnet with
 * devnet). Choose one you trust, since it decides what the simulation shows. The URL is inside your APK, where anyone
 * can read it: **it must not carry a secret API key**.
 *
 * ```
 * val gate = rememberExplainGate(rpcUrl = "https://api.devnet.solana.com")
 * ExplainGateHost(gate)
 * ```
 */
@Composable
public fun rememberExplainGate(rpcUrl: String? = null): ExplainGate =
    viewModel(key = "io.github.solanachetis.explain.gate:$rpcUrl") { ExplainGateViewModel(rpcUrl) }.gate
