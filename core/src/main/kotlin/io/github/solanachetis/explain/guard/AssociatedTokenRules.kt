// What an instruction of the associated token account program does.
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level

/**
 * Create (no data, or 0) and CreateIdempotent (1): the accounts are the payer, the new token account, its owner, the
 * mint, the System program and the token program. The program wants exactly that data and at least these accounts:
 * https://github.com/solana-program/associated-token-account/blob/8f8dbd738cf4913864ad0186e3fbcd3d86cae2e5/interface/src/instruction.rs
 * https://github.com/solana-program/associated-token-account/blob/8f8dbd738cf4913864ad0186e3fbcd3d86cae2e5/program/src/processor.rs
 *
 * The SOL deposit leaves the payer for good when the account is someone else's: its owner gets it back by closing it.
 */
internal fun Run.associatedTokenRules(ix: TransactionInstruction, me: SolanaPublicKey, out: Findings) {
    val key = when {
        ix.accounts.size < 6 -> null
        ix.data.isEmpty() || ix.data.contentEquals(byteArrayOf(0)) -> "ata.create"
        ix.data.contentEquals(byteArrayOf(1)) -> "ata.createIfMissing"
        else -> null
    } ?: return out.say(Level.UNCHECKED, "ata.unchecked")
    val (payer, _, owner, mint) = ix.accounts.map { it.publicKey }
    out.say(
        Level.INFO, key, who(owner, me, out), tokenName(mint), if (out.isMe(payer, me)) you(payer, out) else short(payer),
        action = "ata.create",
    )
}
