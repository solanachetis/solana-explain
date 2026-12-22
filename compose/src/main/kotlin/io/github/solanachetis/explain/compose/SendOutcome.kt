package io.github.solanachetis.explain.compose

import com.solana.mobilewalletadapter.clientlib.protocol.JsonRpc20Client.JsonRpc20RemoteException
import com.solana.mobilewalletadapter.common.ProtocolContract

/** How a call to [ExplainGate.signAndSend] ended. */
public sealed interface SendOutcome {
    /**
     * The wallet signed the transaction and sent it. It is **not confirmed yet**: it can still fail or expire. Look up
     * [signature] on the chain before saying that it succeeded.
     *
     * @property signature the transaction signature, in base58.
     */
    public data class Sent(public val signature: String) : SendOutcome

    /**
     * The person pressed Cancel or left the sheet, or the screen was recreated while the request was waiting (rotation,
     * theme or language change). The wallet was not opened.
     */
    public data object CancelledByUser : SendOutcome

    /**
     * The wallet answered that it did not sign: the person refused there, or did not authorize the app.
     *
     * With some wallets an expired authorization gives this same answer. Setting `adapter.authToken = null` and trying
     * again asks for the authorization anew.
     */
    public data object DeclinedInWallet : SendOutcome

    /** No wallet app able to answer is installed. */
    public data object NoWalletFound : SendOutcome

    /**
     * The wallet would not have signed as the sheet explained: nothing was signed. Either none of the accounts it
     * authorized is the one the transaction was explained for, or another one of them also has to pay the fee or sign,
     * and the sheet told nothing about what that one gives away.
     */
    public data object WalletMismatch : SendOutcome

    /**
     * Something went wrong.
     *
     * If [mayHaveBeenSent] is false, the transaction was never handed to the wallet, and never will be: offering to try
     * again is enough.
     *
     * If it is true, **the transaction may have been sent anyway** (the answer can get lost on the way back, or the
     * wallet can fail after submitting it): check on the chain before trying again, or it could be paid twice.
     *
     * @property cause what went wrong, when known. For developers: it is not a sentence to show to people.
     * @property mayHaveBeenSent false only when it is certain that the wallet never got the transaction.
     */
    public data class Failed(public val cause: Throwable?, public val mayHaveBeenSent: Boolean) : SendOutcome
}

private const val MAX_CAUSES = 16

/**
 * The outcome for an error of the wallet adapter. A refusal is only recognized from the two codes that mean that
 * nothing was signed. Everything else, "signed but not submitted" (ERROR_NOT_SUBMITTED) included, is
 * [SendOutcome.Failed]. [handedOver] says whether the wallet had been given the transaction.
 */
internal fun failureOutcome(error: Throwable?, handedOver: Boolean): SendOutcome {
    val refused = generateSequence(error) { it.cause }.take(MAX_CAUSES).any {
        it is JsonRpc20RemoteException &&
            (it.code == ProtocolContract.ERROR_NOT_SIGNED || it.code == ProtocolContract.ERROR_AUTHORIZATION_FAILED)
    }
    return if (refused) SendOutcome.DeclinedInWallet else SendOutcome.Failed(error, mayHaveBeenSent = handedOver)
}
