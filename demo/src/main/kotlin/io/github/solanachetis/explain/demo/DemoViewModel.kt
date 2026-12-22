package io.github.solanachetis.explain.demo

import androidx.core.net.toUri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import com.solana.mobilewalletadapter.clientlib.ConnectionIdentity
import com.solana.mobilewalletadapter.clientlib.MobileWalletAdapter
import com.solana.mobilewalletadapter.clientlib.TransactionResult
import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.compose.ExplainGate
import io.github.solanachetis.explain.compose.SendOutcome
import io.github.solanachetis.explain.rpc.SolanaRpc
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A message for the person, kept as a resource so that it follows the language of the phone. */
internal data class Notice(
    @param:StringRes val text: Int,
    /** What fills the sentence: a short signature. */
    val detail: String = "",
    /** The whole signature, when there is one: the screen offers to copy it. */
    val signature: String? = null,
)

internal data class DemoState(
    val wallet: SolanaPublicKey? = null,
    val server: Server = Server.DEVNET,
    val notice: Notice? = null,
    val busy: Boolean = false,
)

/** An address or a signature, short enough to read. */
internal fun shortened(text: String): String = "${text.take(4)}…${text.takeLast(4)}"

/** What to tell the person about [outcome]. An [example] is for an address that is not theirs. */
internal fun noticeFor(outcome: SendOutcome, example: Boolean): Notice = when (outcome) {
    is SendOutcome.Sent -> Notice(R.string.outcome_sent, shortened(outcome.signature), outcome.signature)
    SendOutcome.CancelledByUser -> Notice(R.string.outcome_cancelled)
    SendOutcome.DeclinedInWallet ->
        Notice(if (example) R.string.example_declined else R.string.outcome_declined)
    SendOutcome.NoWalletFound -> Notice(R.string.outcome_no_wallet)
    SendOutcome.WalletMismatch ->
        Notice(if (example) R.string.example_wallet_mismatch else R.string.outcome_mismatch)
    is SendOutcome.Failed -> Notice(
        if (outcome.mayHaveBeenSent) R.string.outcome_failed_maybe_sent else R.string.outcome_failed_not_sent,
    )
}

/** What to tell the person once the chain has answered about [signature], or has not. */
internal fun confirmationNotice(result: Confirmation, signature: String): Notice {
    val text = when (result) {
        Confirmation.CONFIRMED -> R.string.outcome_confirmed
        Confirmation.FAILED -> R.string.outcome_failed_on_chain
        Confirmation.NOT_CONFIRMED -> R.string.outcome_not_confirmed
    }
    return Notice(text, shortened(signature), signature)
}

// The adapter means to allow itself 30 s to connect, 90 s to authorize and 10 s to close. This leaves some room.
private const val CONNECT_LIMIT_MILLIS = 150_000L

/**
 * What [transact] (a call to the wallet adapter) answers, or null if it fails or has not answered after 150 s.
 *
 * The adapter 2.1.1 can throw, and can also block its thread for good, where no cancellation reaches it. So it runs
 * beside the caller, not as its child: a caller cannot end before its children. An answer that comes too late is lost.
 */
internal suspend fun <T : Any> answerWithin(transact: suspend () -> T): T? {
    // The caller's thread (the adapter is called from the main one), but not its Job.
    val beside = CoroutineScope(coroutineContext.minusKey(Job)).async { transact() }
    return try {
        withTimeoutOrNull(CONNECT_LIMIT_MILLIS) { beside.await() }
    } catch (e: Exception) {
        coroutineContext.ensureActive() // our own cancellation goes on
        null
    } finally {
        beside.cancel()
    }
}

/** Holds what must survive a rotation: the connected address, the last message and the chosen server. */
internal class DemoViewModel : ViewModel() {
    private val adapter = MobileWalletAdapter(
        // Who the wallet says is asking. A real app gives its own web site.
        ConnectionIdentity("https://example.com".toUri(), "favicon.ico".toUri(), "solana-explain demo (devnet)"),
    ).apply { blockchain = CLUSTER }

    private val mutableState = MutableStateFlow(DemoState())
    val state: StateFlow<DemoState> = mutableState.asStateFlow()

    fun choose(server: Server) = mutableState.update { it.copy(server = server) }

    fun connect(sender: ActivityResultSender) = oneAtATime {
        tell(Notice(R.string.connecting))
        adapter.authToken = null // ask the wallet anew, so that another account can be chosen
        val result = answerWithin {
            adapter.transact(sender) { authorization -> SolanaPublicKey(authorization.accounts.first().publicKey) }
        }
        when (result) {
            is TransactionResult.Success -> {
                mutableState.update { it.copy(wallet = result.payload) }
                tell(Notice(R.string.connect_done))
            }
            is TransactionResult.NoWalletFound -> tell(Notice(R.string.outcome_no_wallet))
            is TransactionResult.Failure, null -> tell(Notice(R.string.connect_failed))
        }
    }

    /**
     * The one transaction the demo really sends. [screenIsAlive] says whether the activity that made [sender] is still
     * there: after a rotation during the network call, its sender could not open the wallet anymore.
     */
    fun sendToSelf(gate: ExplainGate, sender: ActivityResultSender, screenIsAlive: () -> Boolean) = oneAtATime {
        val wallet = state.value.wallet ?: return@oneAtATime
        tell(Notice(R.string.asking_blockhash))
        // A blockhash expires after about a minute, so a sheet read for longer can end in "not confirmed". It is still
        // taken before the sheet: what is signed must be exactly what was explained.
        val blockhash = try {
            latestBlockhash()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@oneAtATime tell(Notice(R.string.blockhash_failed))
        }
        if (!screenIsAlive()) return@oneAtATime tell(Notice(R.string.screen_recreated))
        tell(Notice(R.string.reviewing))
        val outcome = gate.signAndSend(adapter, sender, selfTransfer(wallet, blockhash), wallet)
        tell(noticeFor(outcome, example = false))
        if (outcome is SendOutcome.Sent) confirm(outcome.signature)
    }

    /** Opens the sheet on an example. Continuing opens the wallet, which cannot sign for the made-up address. */
    fun openExample(example: Example, gate: ExplainGate, sender: ActivityResultSender) = oneAtATime {
        tell(Notice(R.string.reviewing))
        val outcome = gate.signAndSend(adapter, sender, example.transaction(), MADE_UP_WALLET)
        tell(noticeFor(outcome, example = true))
    }

    /** "Success" is only said here, once the chain says so. */
    private suspend fun confirm(signature: String) {
        val rpc = SolanaRpc(RPC_URL)
        val result = awaitConfirmation { abandonable { rpc.status(signature) } }
        tell(confirmationNotice(result, signature))
    }

    private fun tell(notice: Notice) = mutableState.update { it.copy(notice = notice) }

    /** The buttons are off while [action] runs, so that two requests never queue up. */
    private fun oneAtATime(action: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                action()
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }
}
