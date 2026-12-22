package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.guard.decimalText
import io.github.solanachetis.explain.guard.phrase
import io.github.solanachetis.explain.guard.short
import io.github.solanachetis.explain.read.ReadTransaction
import io.github.solanachetis.explain.read.TransactionReader
import java.math.BigInteger

/** Says in plain words what a transaction would do to a wallet, from its bytes alone: no network. */
public object TransactionExplainer {
    // 0.01 SOL: a priority fee above this is worth a warning.
    private const val HIGH_PRIORITY_FEE = 10_000_000uL
    // https://github.com/anza-xyz/agave/blob/master/program-runtime/src/execution_budget.rs
    private const val UNITS_PER_INSTRUCTION = 200_000L
    private const val MAX_UNITS = 1_400_000L

    /**
     * Explains [transaction], a whole transaction that a dapp asks [wallet] to sign: what you hand to
     * signTransactions or signAndSendTransactions. Never throws: bytes that cannot be read this way, a message alone
     * included, give one "cannot be read" WARNING line rather than a guess. For message bytes, use [explainMessage].
     *
     * Everything is told from the side of [wallet], so it must be the account that will sign. If the transaction does not
     * need its signature, a WARNING line says so: what it does to the account that signs is then not told.
     */
    public fun explain(
        transaction: ByteArray,
        wallet: SolanaPublicKey,
        language: Language = Language.EN,
        texts: GuardTexts = language.texts,
    ): Explanation = explainBytes(wallet, texts) { TransactionReader.read(transaction) }

    /**
     * Explains [message], the bytes of a transaction's message alone, without signature slots: only for when you hold
     * those bytes themselves. It is not for the free text of signMessages, which gives "cannot be read", and bytes going
     * to signTransactions or signAndSendTransactions belong in [explain]. Never throws: bytes that cannot be read this
     * way give one "cannot be read" WARNING line rather than a guess.
     */
    public fun explainMessage(
        message: ByteArray,
        wallet: SolanaPublicKey,
        language: Language = Language.EN,
        texts: GuardTexts = language.texts,
    ): Explanation = explainBytes(wallet, texts) { TransactionReader.readMessage(message) }

    private inline fun explainBytes(wallet: SolanaPublicKey, texts: GuardTexts, reading: () -> ReadTransaction): Explanation {
        val read = try {
            reading()
        } catch (e: Exception) { // whatever the reader chokes on, the answer is the same: it cannot be read
            return Explanation(listOf(wholeTransaction(Level.WARNING, "tx.unreadable", texts)))
        }
        return explain(read, wallet, texts)
    }

    /**
     * For apps that read the transaction themselves, with [TransactionReader]: to look at its instructions, or to give
     * the content of its lookup tables from a source of their own. What it says is only as good as that content: a wrong
     * address in it is a wrong address in the sentences. In all other cases use the [explain] that takes bytes, which
     * also answers for bytes that cannot be read, or `OnlineExplainer`, which asks a server for the tables.
     */
    public fun explain(read: ReadTransaction, wallet: SolanaPublicKey, texts: GuardTexts): Explanation {
        val lines = TransactionGuard.check(read.instructions, wallet, texts)
            .map { Line(it.level, it.message, it.instruction, it.action, it.values, Source.READ, it.inVault, it.addresses) }
        val all = listOfNotNull(notSigner(read, wallet, texts)) + lines + listOfNotNull(priorityFee(read, wallet, texts))
        return Explanation(all.ifEmpty { listOf(wholeTransaction(Level.INFO, "nothing.recognized", texts)) })
    }

    /**
     * The line for a transaction that [wallet] does not sign. The others are told from the side of [wallet]: what is
     * taken from the wallet that signs would read as something between strangers.
     */
    private fun notSigner(read: ReadTransaction, wallet: SolanaPublicKey, texts: GuardTexts): Line? {
        if ((read.signers + read.feePayer).any { it.bytes.contentEquals(wallet.bytes) }) return null
        return wholeTransaction(Level.WARNING, "wallet.notSigner", texts, texts.short(wallet))
    }

    /** The line about the priority fee, which belongs to the whole transaction and matters to whoever pays it. */
    private fun priorityFee(read: ReadTransaction, wallet: SolanaPublicKey, texts: GuardTexts): Line? {
        if (!read.feePayer.bytes.contentEquals(wallet.bytes)) return null
        val lamports = priorityFeeLamports(read)
        if (lamports <= HIGH_PRIORITY_FEE) return null
        return wholeTransaction(Level.WARNING, "fee.priority.high", texts, decimalText(lamports, 9, texts.lang))
    }

    /**
     * v1 declares the fee in its header and ignores ComputeBudget instructions (SIMD-0385). Before it, the fee is the
     * price per compute unit times the unit limit, rounded up to a lamport:
     * https://github.com/anza-xyz/agave/blob/master/compute-budget/src/compute_budget_limits.rs
     * Without a limit, 200,000 units are counted for each other instruction, which is never less than the network does.
     */
    private fun priorityFeeLamports(read: ReadTransaction): ULong {
        read.priorityFeeLamports?.let { return it }
        if (read.version == "v1") return 0uL
        var price = 0uL
        var limit: Long? = null
        var others = 0L
        for (ix in read.instructions) {
            if (ix.programId.base58() != TransactionGuard.COMPUTE_BUDGET) {
                others++
                continue
            }
            // Tag, then the value: https://github.com/anza-xyz/solana-sdk/blob/master/compute-budget-interface/src/lib.rs
            // A transaction setting a value twice is rejected by the network: the highest one is kept here.
            val d = ix.data
            if (d.size >= 5 && d[0].toInt() == 2) limit = maxOf(limit ?: 0L, littleEndian(d, 1, 4).toLong())
            if (d.size >= 9 && d[0].toInt() == 3) price = maxOf(price, u64(d, 1))
        }
        val units = minOf(limit ?: (others * UNITS_PER_INSTRUCTION), MAX_UNITS)
        val million = BigInteger.valueOf(1_000_000)
        val lamports = (BigInteger(price.toString()) * BigInteger.valueOf(units) + million - BigInteger.ONE) / million
        return lamports.min(BigInteger(ULong.MAX_VALUE.toString())).toString().toULong()
    }

    private fun wholeTransaction(level: Level, key: String, texts: GuardTexts, vararg values: Any): Line {
        val said = texts.phrase(key, *values)
        return Line(level, said.text, -1, key, values.map { it.toString() }, Source.READ, addresses = said.addresses)
    }
}
