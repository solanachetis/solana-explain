package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level

/** One check, in one language: sends each instruction to the rules of its program. */
internal class Run(val tx: GuardTexts, val wallet: SolanaPublicKey) {
    val vaults = VaultFinder()

    /** The instructions that run together with the one being read, itself included. Those of a token batch are taken apart. */
    var together: List<List<TransactionInstruction>> = emptyList()
        private set

    /** The place in [together] of the instruction being read. */
    var position = 0
        private set

    fun after(position: Int): List<TransactionInstruction> = together.drop(position + 1).flatten()

    /** Reads one after the other [ixs], which run together: a transaction, or the content of one proposal. */
    fun <T> inOrder(ixs: List<TransactionInstruction>, read: (Int, TransactionInstruction) -> List<T>): List<T> {
        val outer = together to position
        together = ixs.map { if (isTokenBatch(it)) readBatch(it).first else listOf(it) }
        try {
            return ixs.flatMapIndexed { i, ix ->
                position = i
                read(i, ix)
            }
        } finally {
            together = outer.first
            position = outer.second
        }
    }

    /** [meListed]: a table account may be [me], which the whole instruction (the batch, for one of its items) lists. */
    fun checkOne(
        ix: TransactionInstruction, me: SolanaPublicKey, i: Int, depth: Int = 0, asWallet: Boolean = false,
        meListed: Boolean = ix.accounts.any { it.publicKey.same(me) },
        walletNamed: Boolean = true,
    ): List<Alert> {
        val out = Findings(tx, i, depth, asWallet, meListed, walletNamed)
        guarded(out) {
            when (ix.programId.base58()) {
                TOKEN, TOKEN_2022 -> tokenRules(ix, me, out)
                SQUADS -> squadsRules(ix, me, out)
                SYSTEM -> systemRules(ix, me, out)
                ASSOCIATED_TOKEN -> associatedTokenRules(ix, me, out)
                TransactionGuard.COMPUTE_BUDGET -> Unit // fee settings, nothing to fear
                LIGHTHOUSE -> Unit // the wallet's own safety assertions
                in MEMO -> out.say(Level.INFO, "memo", clean(ix.data.decodeToString()))
                STAKE -> stakeRules(ix, me, out)
                else -> notChecked(ix, me, out)
            }
        }
        return out.alerts
    }

    /** A call to a program whose instructions are not read, or not this one. */
    fun notChecked(ix: TransactionInstruction, me: SolanaPublicKey, out: Findings) {
        val included = if (ix.accounts.any { it.publicKey.base58() == me.base58() }) {
            tx.t("unknown.included", tx.t(if (out.inVault) "who.vault" else "who.yours"))
        } else ""
        val name = KnownPrograms.name(ix.programId)
        if (name == null) out.say(Level.UNCHECKED, "unknown.program", short(ix.programId), ix.accounts.size, included)
        else out.say(Level.UNCHECKED, "unknown.program.named", name, short(ix.programId), ix.accounts.size, included)
    }

    /** One instruction that breaks the check must not hide the others. */
    inline fun guarded(out: Findings, check: () -> Unit) {
        try {
            check()
        } catch (e: Exception) {
            out.say(Level.WARNING, "instruction.unreadable")
        }
    }
}
