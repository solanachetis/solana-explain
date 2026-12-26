// The Stake program: only who can withdraw the SOL is read, the rest is said not to be checked.
// Layouts and account order: https://github.com/solana-program/stake/blob/main/interface/src/instruction.rs
// The clock and rent accounts of the older layouts are optional:
// https://github.com/solana-program/stake/blob/main/program/src/processor.rs
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.littleEndian
import io.github.solanachetis.explain.squads.VaultMessage

// https://raw.githubusercontent.com/anza-xyz/solana-sdk/master/sdk-ids/src/lib.rs
private const val CLOCK = "SysvarC1ock11111111111111111111111111111111"
private const val RENT = "SysvarRent111111111111111111111111111111111"
private const val WITHDRAWER = 1L

internal fun Run.stakeRules(ix: TransactionInstruction, me: SolanaPublicKey, out: Findings) {
    // Any account that signs can be the authority, and it has to be among the accounts.
    val mine = ix.accounts.drop(1).any { out.isMe(it.publicKey, me) }
    val to = if (mine) newWithdrawer(ix, out).firstOrNull { !it.same(me) } else null
    if (to == null) notChecked(ix, me, out)
    else out.say(Level.WARNING, "stake.withdrawer", short(ix.accounts[0].publicKey), short(to))
}

private fun tag(ix: TransactionInstruction) = if (ix.data.size >= 4) littleEndian(ix.data, 0, 4).toLong() else null

/** Who gets the right to withdraw, with Authorize and its variants. More than one when it cannot be told; empty otherwise. */
private fun newWithdrawer(ix: TransactionInstruction, out: Findings): List<SolanaPublicKey> {
    val d = ix.data
    fun withdraws(at: Int) = d.size >= at + 4 && littleEndian(d, at, 4).toLong() == WITHDRAWER
    return when (tag(ix)) {
        // Authorize, AuthorizeWithSeed: the new one, then which right.
        1L, 8L -> if (withdraws(36)) listOf(SolanaPublicKey(d.copyOfRange(4, 36))) else emptyList()
        // AuthorizeChecked: stake, clock if any, the present one, the new one.
        10L -> if (withdraws(4)) third(ix, 1, CLOCK, out) else emptyList()
        // AuthorizeCheckedWithSeed: stake, base of the present one, clock if any, the new one.
        11L -> if (withdraws(4)) third(ix, 2, CLOCK, out) else emptyList()
        else -> emptyList()
    }
}

/** Who can withdraw from the stake account that [ix] sets up. Empty if it does not set one up. */
internal fun stakeSetUpFor(ix: TransactionInstruction, out: Findings): List<SolanaPublicKey> = when (tag(ix)) {
    // Initialize: who delegates, then who withdraws.
    0L -> if (ix.data.size >= 68) listOf(SolanaPublicKey(ix.data.copyOfRange(36, 68))) else emptyList()
    // InitializeChecked: stake, rent if any, who delegates, who withdraws.
    9L -> third(ix, 1, RENT, out)
    else -> emptyList()
}

internal fun isSplit(ix: TransactionInstruction) = tag(ix) == 3L

/**
 * The third account of [ix], not counting [optional], which can stand at [at]. When the address there is not known, both
 * readings count. Only the clock leaves no doubt outside a proposal: the one that would stand there instead has to sign,
 * which a loaded address cannot do; in a proposal, it can be the copy of a signer.
 */
private fun third(ix: TransactionInstruction, at: Int, optional: String, out: Findings): List<SolanaPublicKey> {
    val there = ix.accounts.getOrNull(at)?.publicKey ?: return emptyList()
    val places = when {
        there.base58() == optional -> listOf(3)
        !there.same(VaultMessage.FROM_LOOKUP_TABLE) -> listOf(2)
        optional == CLOCK && out.depth == 0 -> listOf(3)
        else -> listOf(2, 3)
    }
    return places.mapNotNull { ix.accounts.getOrNull(it)?.publicKey }
}
