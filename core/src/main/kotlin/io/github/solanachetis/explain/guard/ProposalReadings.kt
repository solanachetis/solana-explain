// Who reads the instructions of a proposal, and how what they find is put together: nothing is chosen between
// readers, because whoever builds a proposal chooses the order of its signers and what is loaded from tables.
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.squads.VaultMessage

/**
 * [vaults] may be the vault of a message: the one found, or every signer when none is. The user's wallet reads too
 * when it signs the message. [first] is the first account of the message.
 */
internal class Readers(val vaults: List<SolanaPublicKey>, val first: SolanaPublicKey, val walletSigns: Boolean)

/** What one reader finds. [involved]: the instruction names it, so the findings are about what is its own. */
private class Reading(val involved: Boolean, val alerts: List<Alert>)

/** The instructions of a token batch are read one by one, so that what each does stays apart. */
internal fun Run.instruction(ix: TransactionInstruction, readers: Readers, out: Findings) {
    if (!isTokenBatch(ix)) {
        out.alerts += everyReading(ix, ix.accounts, readers, out)
        return
    }
    val (inner, whole) = readBatch(ix)
    inner.forEach { out.alerts += everyReading(it, ix.accounts, readers, out) }
    // Said as part of what the vault would do, like the instructions read before the broken one.
    if (!whole) {
        out.alerts += Findings(tx, out.index, out.depth + 1).apply { say(Level.WARNING, "token.batch.unreadable") }.alerts
    }
}

/** [accounts] are those of the whole instruction when [ix] is one instruction of a batch. */
private fun Run.everyReading(ix: TransactionInstruction, accounts: List<AccountMeta>, readers: Readers, out: Findings): List<Alert> {
    val fromTable = ix.accounts.any { it.publicKey.same(VaultMessage.FROM_LOOKUP_TABLE) }
    // An account from a table can be a copy of any signer listed by the whole instruction.
    fun lists(key: SolanaPublicKey) = (if (fromTable) accounts else ix.accounts).any { it.publicKey.same(key) }
    fun read(side: SolanaPublicKey, asWallet: Boolean, tableMayBeSide: Boolean) =
        Reading(lists(side), checkOne(ix, side, out.index, out.depth + 1, asWallet, tableMayBeSide, walletNamed = lists(wallet)))

    // A proposal inside the proposal is opened once: what it holds does not depend on who reads it.
    if (opensProposal(ix)) {
        val named = readers.vaults.firstOrNull(::lists)
        return if (readers.walletSigns && named == null && lists(wallet)) read(wallet, true, true).alerts
        else read(named ?: readers.vaults.firstOrNull() ?: readers.first, false, true).alerts
    }
    val sides = readers.vaults.map { it to false } + if (readers.walletSigns) listOf(wallet to true) else emptyList()
    return union(
        sides.flatMap { (side, asWallet) ->
            // Read as if the accounts from a table were not the reader, then as if they were: the second adds lines
            // to the first, it never replaces them.
            val asWritten = read(side, asWallet, tableMayBeSide = false)
            if (fromTable && lists(side)) listOf(asWritten, read(side, asWallet, tableMayBeSide = true)) else listOf(asWritten)
        },
    )
}

/**
 * Every distinct finding, in the order of the readings. An involved one is kept in the wording of its side; one of a
 * reader that the instruction does not name is left out when a kept line already says the same action with the same
 * values and addresses, at least as seriously. Lines one reading gives twice stay twice.
 */
private fun union(readings: List<Reading>): List<Alert> {
    if (readings.size == 1) return readings.single().alerts
    val kept = ArrayList<Alert>()
    val keep = readings.map { BooleanArray(it.alerts.size) }
    // The involved first, so that no line of a bystander stands next to the same one of a party.
    for (r in readings.indices.sortedBy { !readings[it].involved }) {
        val earlier = kept.size
        val used = HashSet<Int>()
        readings[r].alerts.forEachIndexed { i, alert ->
            val same = (0 until earlier).firstOrNull {
                val other = kept[it]
                it !in used && other.action == alert.action && other.values == alert.values &&
                    other.addresses == alert.addresses && other.level >= alert.level &&
                    (!readings[r].involved || other.message == alert.message)
            }
            if (same == null) {
                kept += alert
                keep[r][i] = true
            } else {
                used += same
            }
        }
    }
    return readings.flatMapIndexed { r, reading -> reading.alerts.filterIndexed { i, _ -> keep[r][i] } }
}
