// Accounts given to a program: whoever sets one up first controls the SOL in it.
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.littleEndian
import io.github.solanachetis.explain.squads.VaultMessage
import io.github.solanachetis.explain.u64

// They do nothing to an account that is not set up yet, or say it themselves.
private val HARMLESS = setOf(SYSTEM, TOKEN, TOKEN_2022, STAKE, ASSOCIATED_TOKEN, TransactionGuard.COMPUTE_BUDGET, LIGHTHOUSE) + MEMO

/** [account] is given to the program [owner], or has space reserved in it, which anyone can then set up as a nonce account. */
private class Opening(val account: SolanaPublicKey, val owner: SolanaPublicKey)

/** What [ix] opens, if it is a System instruction that does. The layouts are those of [systemRules]. */
private fun opening(ix: TransactionInstruction): Opening? {
    val d = ix.data
    if (ix.programId.base58() != SYSTEM || d.size < 4) return null
    fun opened(account: Int, ownerAt: Int?, spaceAt: Int?): Opening? {
        if (d.size < (ownerAt ?: 0) + 32 && ownerAt != null || spaceAt != null && d.size < spaceAt + 8) return null
        val owner = if (ownerAt == null) ix.programId else SolanaPublicKey(d.copyOfRange(ownerAt, ownerAt + 32))
        if (owner.base58() == SYSTEM && (spaceAt == null || u64(d, spaceAt) == 0uL)) return null
        return ix.accounts.getOrNull(account)?.let { Opening(it.publicKey, owner) }
    }
    return when (littleEndian(d, 0, 4).toLong()) {
        0L -> opened(1, 20, 12)
        1L -> opened(0, 4, null)
        3L -> seedEnd(d, 36)?.let { opened(1, it + 16, it + 8) }
        8L -> opened(0, null, 4)
        9L -> seedEnd(d, 36)?.let { opened(0, it + 8, it) }
        10L -> seedEnd(d, 36)?.let { opened(0, it, null) }
        13L -> opened(0, 20, 12)
        else -> null
    }
}

/**
 * Whether [account], given to the program [owner] by the instruction at [position], is then set up in the name of [me],
 * who then controls the SOL in it (a lockup of a stake account is not looked at). Only the first time counts, since the program refuses a second one until the account is
 * closed. What came before does not count at all: an account set up, closed and created again is in nobody's name.
 *
 * What cannot be read before that never counts as harmless: an unknown program that gets the account, the account created
 * again (someone closed it), or, in a proposal, a copy of it from a lookup table, see [Findings].
 */
internal fun Run.setUpFor(me: SolanaPublicKey, account: SolanaPublicKey, owner: SolanaPublicKey, position: Int, out: Findings): Boolean {
    if (account.same(VaultMessage.FROM_LOOKUP_TABLE)) return false
    var program = owner
    for (ix in after(position)) {
        val listed = ix.accounts.indices.filter { out.canBe(ix.accounts[it].publicKey, account) }
        val again = opening(ix)
        if (again != null && out.canBe(again.account, account)) {
            // Space reserved first, then given to a program: the usual way to create an account in two steps.
            if (program.base58() != SYSTEM || again.owner.base58() == SYSTEM || !again.account.same(account)) return false
            program = again.owner
            continue
        }
        if (listed.isEmpty()) continue
        if (!ix.programId.same(program)) {
            if (ix.programId.base58() !in HARMLESS) return false
            continue
        }
        // The account a stake is split into takes the owners of the other one.
        if (program.base58() == STAKE && isSplit(ix) && 1 in listed) return false
        if (0 !in listed) continue
        val names = when (program.base58()) {
            TOKEN, TOKEN_2022 -> {
                // Whoever can close the mint takes the SOL in it. It says nothing of who sets the mint up.
                val closer = mintCloseAuthority(ix)
                if (closer != null && !closer.same(me)) return false
                listOfNotNull(tokenSetUpFor(ix))
            }
            SYSTEM -> listOfNotNull(nonceSetUpFor(ix))
            STAKE -> stakeSetUpFor(ix, out)
            else -> emptyList()
        }
        // Until a stake account is set up, its own key is enough to withdraw or split away what it holds.
        if (names.isEmpty() && program.base58() == STAKE) return false
        if (names.any { !it.same(me) }) return false
        if (names.isNotEmpty() && ix.accounts[0].publicKey.same(account)) return true
    }
    return false
}

/** An account that gets SOL is open to whoever sets it up first. [certain] is false if it may only be that account. */
internal class LeftOpen(val program: SolanaPublicKey, val certain: Boolean)

/**
 * Whether the account [to], which gets SOL in the instruction being read, is given to a program by another one that runs
 * with it, before or after, without being set up in the name of [me]. Null when there is nothing to fear.
 */
internal fun Run.leftOpen(to: SolanaPublicKey, me: SolanaPublicKey, out: Findings): LeftOpen? {
    val openings = together.mapIndexedNotNull { i, ixs ->
        ixs.firstNotNullOfOrNull(::opening)?.takeIf { i != position && out.canBe(it.account, to) }?.let { i to it }
    }
    // An address from a table can be any of several accounts: each is looked at apart, or one could hide another.
    return openings.groupBy { it.second.account.base58() }.values.firstNotNullOfOrNull { same ->
        // The last one before, whatever became of the older ones, and the next one.
        listOfNotNull(same.lastOrNull { it.first < position }, same.firstOrNull { it.first > position })
            .firstOrNull { (at, opened) -> !setUpFor(me, opened.account, opened.owner, at, out) }
            ?.let { (at, opened) -> LeftOpen(finalOwner(opened, at), opened.account.same(to)) }
    }
}

/** The program that has the account in the end, when space is reserved first and the account given to it afterwards. */
private fun Run.finalOwner(opened: Opening, position: Int): SolanaPublicKey =
    if (opened.owner.base58() != SYSTEM) opened.owner
    else after(position).mapNotNull(::opening).firstOrNull { it.account.same(opened.account) && it.owner.base58() != SYSTEM }?.owner
        ?: opened.owner

/** The authority of the nonce account that [ix] sets up. */
private fun nonceSetUpFor(ix: TransactionInstruction): SolanaPublicKey? =
    if (ix.data.size >= 36 && littleEndian(ix.data, 0, 4).toLong() == 6L) SolanaPublicKey(ix.data.copyOfRange(4, 36)) else null
