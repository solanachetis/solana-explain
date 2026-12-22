// The Token-2022 extension instructions worth explaining, read by hand. Numbers, layouts and account orders were checked
// against the official client (@solana-program/token-2022 0.21.0) and the program source:
// https://github.com/solana-program/token-2022/blob/23050008d15d60009e59f751df398b20ee801fa8/interface/src/instruction.rs
// Accounts after the ones named are the signers of a multisig owner.
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.u64

internal sealed interface Token2022Ix {
    class TransferCheckedWithFee(
        val source: SolanaPublicKey,
        val mint: SolanaPublicKey,
        val destination: SolanaPublicKey,
        val authority: SolanaPublicKey,
        val amount: ULong,
        val decimals: UByte,
        val fee: ULong,
        val signers: List<SolanaPublicKey>,
    ) : Token2022Ix

    class CpiGuard(
        val account: SolanaPublicKey,
        val owner: SolanaPublicKey,
        val enable: Boolean,
        val signers: List<SolanaPublicKey>,
    ) : Token2022Ix

    class Reallocate(
        val account: SolanaPublicKey,
        val payer: SolanaPublicKey,
        val owner: SolanaPublicKey,
        val signers: List<SolanaPublicKey>,
    ) : Token2022Ix

    /** An extension that is not explained, or one of the above that does not have its expected shape. */
    class Other(val family: Int) : Token2022Ix
}

private const val FIRST_EXTENSION_FAMILY = 26
private const val TRANSFER_FEE = 26
private const val REALLOCATE = 29
private const val CPI_GUARD = 34

// WithdrawExcessLamports, UnwrapLamports and Batch: numbered among the extensions, but read by the generated parser.
private val BASE_INSTRUCTIONS = setOf(38, 45, 255)

/** Null if [ix] is not a Token-2022 extension instruction. */
internal fun parseToken2022Extension(ix: TransactionInstruction): Token2022Ix? {
    if (ix.programId.base58() != TOKEN_2022) return null
    val data = ix.data
    val family = (data.firstOrNull() ?: return null).toInt() and 0xFF
    if (family < FIRST_EXTENSION_FAMILY || family in BASE_INSTRUCTIONS) return null
    val accounts = ix.accounts.map { it.publicKey }
    val sub = data.getOrNull(1)?.toInt()
    // Like the program, bytes after the expected ones are ignored.
    return when {
        // family, sub, u64 amount, u8 decimals, u64 fee
        family == TRANSFER_FEE && sub == 1 && data.size >= 19 && accounts.size >= 4 -> Token2022Ix.TransferCheckedWithFee(
            source = accounts[0],
            mint = accounts[1],
            destination = accounts[2],
            authority = accounts[3],
            amount = u64(data, 2),
            decimals = data[10].toUByte(),
            fee = u64(data, 11),
            signers = accounts.drop(4),
        )
        family == CPI_GUARD && (sub == 0 || sub == 1) && accounts.size >= 2 ->
            Token2022Ix.CpiGuard(accounts[0], accounts[1], enable = sub == 0, signers = accounts.drop(2))
        // account, payer, system program, owner
        family == REALLOCATE && accounts.size >= 4 -> Token2022Ix.Reallocate(accounts[0], accounts[1], accounts[3], accounts.drop(4))
        else -> Token2022Ix.Other(family)
    }
}
