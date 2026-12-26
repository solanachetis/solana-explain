package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level

/** One check, in one language: sends each instruction to the rules of its program. */
internal class Run(val tx: GuardTexts, val wallet: SolanaPublicKey) {
    val vaults = VaultFinder()

    /** The instructions that run together with the one being read, those of token batches apart. */
    var steps: List<TransactionInstruction> = emptyList()
        private set

    /** Reads with [ixs] as the [steps]: a transaction, or the content of one proposal. */
    inline fun <T> among(ixs: List<TransactionInstruction>, read: () -> T): T {
        val outer = steps
        steps = ixs.flatMap { if (isTokenBatch(it)) readBatch(it).first else listOf(it) }
        try {
            return read()
        } finally {
            steps = outer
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
                else -> {
                    val included = if (ix.accounts.any { it.publicKey.base58() == me.base58() }) {
                        tx.t("unknown.included", tx.t(if (out.inVault) "who.vault" else "who.yours"))
                    } else ""
                    val name = KnownPrograms.name(ix.programId)
                    if (name == null) out.say(Level.UNCHECKED, "unknown.program", short(ix.programId), ix.accounts.size, included)
                    else out.say(Level.UNCHECKED, "unknown.program.named", name, short(ix.programId), ix.accounts.size, included)
                }
            }
        }
        return out.alerts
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
