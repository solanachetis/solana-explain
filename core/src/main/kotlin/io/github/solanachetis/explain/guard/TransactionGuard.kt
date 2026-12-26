// Hand-written on top of the generated parsers: they say WHAT an instruction is, this says whether it can hurt you.
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.InternalExplainApi
import io.github.solanachetis.explain.Level

/**
 * One finding about the instruction at [instruction] (0-based), in plain words. [action] is the [GuardTexts] key of
 * the sentence and [values] what was filled into it, in placeholder order. A variant of a sentence keeps the same
 * [action] and may add values after those of the plain one.
 */
@InternalExplainApi
public data class Alert(
    public val level: Level,
    public val message: String,
    public val instruction: Int,
    public val action: String,
    public val values: List<String>,
    /**
     * True when this is what a Squads proposal would do if it passes and does not concern the wallet's own accounts.
     * False for what it would do to those with the wallet's signature.
     */
    public val inVault: Boolean = false,
    /** The full addresses behind those the sentence shows: see [io.github.solanachetis.explain.Line.addresses]. */
    public val addresses: List<SolanaPublicKey> = emptyList(),
)

/**
 * Reads every instruction of a transaction before it is signed and flags what can hurt [wallet][check]:
 * giving away a token account, unlimited spending permissions, handing the wallet to a program, multisig changes
 * that skip the members' votes, and anything it cannot read. Squads proposals are opened: what the vault would do
 * if the proposal passes is checked too. A failure on one instruction is reported and the others are still read.
 *
 * It only knows what the instructions say. It doesn't know who an address belongs to, nor what an unknown program
 * does: those are flagged, not judged. Its sentences come from [GuardTexts] (English by default, French available).
 */
@InternalExplainApi
public object TransactionGuard {
    // https://raw.githubusercontent.com/anza-xyz/solana-sdk/master/sdk-ids/src/lib.rs
    internal const val COMPUTE_BUDGET = "ComputeBudget111111111111111111111111111111"

    /**
     * From this amount on, a spending permission counts as unlimited: drainers often ask for a little less than the
     * maximum so that "unlimited" checks miss it, and nobody needs a permission this large.
     */
    public val UNLIMITED: ULong = 1uL shl 63

    public fun check(instructions: List<TransactionInstruction>, wallet: SolanaPublicKey, texts: GuardTexts = GuardTexts.EN): List<Alert> {
        val run = Run(texts, wallet)
        return run.among(instructions) { instructions.flatMapIndexed { i, ix -> run.checkOne(ix, wallet, i) } }
    }

    /**
     * Whether nothing is said about [instruction], or about a part of it when it is a batch of token instructions. What
     * can never take or give anything does not count.
     */
    public fun leavesSilent(instruction: TransactionInstruction, wallet: SolanaPublicKey): Boolean {
        val parts = if (isTokenBatch(instruction)) readBatch(instruction).first else listOf(instruction)
        return parts.any { !canMoveNothing(it) && check(listOf(it), wallet).isEmpty() }
    }

    /** The most serious level among [alerts], or null if there is nothing to say. */
    public fun verdict(alerts: List<Alert>): Level? = alerts.maxOfOrNull { it.level }
}
