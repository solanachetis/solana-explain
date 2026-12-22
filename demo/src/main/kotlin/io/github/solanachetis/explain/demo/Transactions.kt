// The transactions of the demo. Only selfTransfer can ever be sent; the examples are there to be read.
package io.github.solanachetis.explain.demo

import androidx.annotation.StringRes
import com.solana.programs.MemoProgram
import com.solana.programs.SystemProgram
import com.solana.programs.TokenProgram
import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.LegacyMessage
import com.solana.transaction.Message
import com.solana.transaction.Transaction
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.proposalCreateInstruction
import io.github.solanachetis.explain.generated.squads.instructions.vaultTransactionCreateInstruction
import io.github.solanachetis.explain.generated.squads.pdas.findVaultPda
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

private const val LAMPORTS_PER_SOL = 1_000_000_000L
private const val SELF_TRANSFER_LAMPORTS = LAMPORTS_PER_SOL / 1000 // 0.001 SOL

/** An address made from a sentence. It is nobody's account. */
private fun madeUp(name: String) =
    SolanaPublicKey(MessageDigest.getInstance("SHA-256").digest("solana-explain demo: $name".toByteArray()))

/**
 * The "wallet" of the examples. It is not a point of the ed25519 curve, so no private key exists for it (a test checks
 * that): nobody can sign the examples.
 */
internal val MADE_UP_WALLET = madeUp("a wallet that has no key")

/** 0.001 SOL from [me] to [me]: one System transfer and nothing else. Only the network fee leaves the account. */
internal fun selfTransfer(me: SolanaPublicKey, blockhash: SolanaPublicKey): ByteArray =
    unsigned(blockhash, listOf(SystemProgram.transfer(me, me, SELF_TRANSFER_LAMPORTS)))

/** A whole transaction with an empty signature slot, ready to be explained and then signed by the wallet. */
private fun unsigned(blockhash: SolanaPublicKey, instructions: List<TransactionInstruction>): ByteArray {
    // Workaround for https://github.com/solana-mobile/web3-core/issues/47: Message.Builder of web3-solana 0.3.1 writes
    // a wrong header when an account is signer or writable in one place and not in another. So each account gets the
    // same flags everywhere, which is how the network reads them anyway.
    val metas = instructions.flatMap { it.accounts }.groupBy { it.publicKey.base58() }
    // The first signer pays the fee, so it is written to, even when no instruction says so. Solana refuses a
    // transaction whose fee payer is read-only.
    val feePayer = instructions.flatMap { it.accounts }.first { it.isSigner }.publicKey.base58()
    val message = Message.Builder()
    for (instruction in instructions) {
        val accounts = instruction.accounts.map { meta ->
            val all = metas.getValue(meta.publicKey.base58())
            val writable = meta.publicKey.base58() == feePayer || all.any { it.isWritable }
            AccountMeta(meta.publicKey, all.any { it.isSigner }, writable)
        }
        message.addInstruction(TransactionInstruction(instruction.programId, accounts, instruction.data))
    }
    val built = message.setRecentBlockhash(blockhash).build() as LegacyMessage
    // Also covered by web3-core#47: programs are listed last, but not counted among the read-only accounts.
    val programs = (instructions.map { it.programId.base58() }.toSet() - metas.keys).size
    val fixed = built.copy(readOnlyNonSigners = (built.readOnlyNonSigners.toInt() + programs).toUByte())
    return Transaction(fixed).serialize()
}

/** An example for [MADE_UP_WALLET]. Its blockhash is all zeros, which the network never accepts. */
internal enum class Example(
    @param:StringRes val label: Int,
    private val instructions: suspend () -> List<TransactionInstruction>,
) {
    SEND(R.string.example_send, { listOf(send(LAMPORTS_PER_SOL / 2, "a friend")) }),
    UNLIMITED_PERMISSION(R.string.example_unlimited, { listOf(unlimitedPermission()) }),
    UNKNOWN_PROGRAM(R.string.example_unknown, { listOf(unknownProgram()) }),
    SQUADS_PROPOSAL(R.string.example_squads, { squadsProposal() }),
    MANY_LINES(R.string.example_many, { manyLines() });

    suspend fun transaction(): ByteArray = unsigned(SolanaPublicKey(ByteArray(32)), instructions())
}

private fun littleEndian(size: Int, write: ByteBuffer.() -> Unit): ByteArray =
    ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(write).array()

private fun send(lamports: Long, to: String) = SystemProgram.transfer(MADE_UP_WALLET, madeUp(to), lamports)

/** ApproveChecked (13) of the largest amount there is: someone else may then take every token of the account. */
private fun unlimitedPermission() = TransactionInstruction(
    TokenProgram.PROGRAM_ID,
    listOf(
        AccountMeta(madeUp("my token account"), isSigner = false, isWritable = true),
        AccountMeta(madeUp("a token"), isSigner = false, isWritable = false),
        AccountMeta(madeUp("a stranger"), isSigner = false, isWritable = false),
        AccountMeta(MADE_UP_WALLET, isSigner = true, isWritable = false),
    ),
    // The tag, the amount (all bits set is the largest unsigned number) and the decimals of the token.
    littleEndian(10) { put(13).putLong(-1L).put(6) },
)

private fun unknownProgram() = TransactionInstruction(
    madeUp("a program nobody knows"),
    listOf(AccountMeta(MADE_UP_WALLET, isSigner = true, isWritable = true)),
    byteArrayOf(1, 2, 3),
)

/** A member proposes that the vault of a Squads multisig sends 2 SOL. */
private suspend fun squadsProposal(): List<TransactionInstruction> {
    val multisig = madeUp("a multisig")
    val vault = SolanaPublicKey(findVaultPda(multisig, 0u).bytes)
    // What the vault would do, in the compact format of Squads.
    val vaultMessage = byteArrayOf(1, 1, 1) + // 1 signer (the vault), writable; 1 other writable account
        byteArrayOf(3) + vault.bytes + madeUp("a supplier").bytes + SystemProgram.PROGRAM_ID.bytes +
        byteArrayOf(1) + // 1 instruction: program 2, accounts 0 and 1, 12 bytes of data
        byteArrayOf(2, 2, 0, 1, 12, 0) +
        littleEndian(12) { putInt(2).putLong(2 * LAMPORTS_PER_SOL) } + // System transfer (2) of 2 SOL
        byteArrayOf(0) // no lookup table
    return listOf(
        vaultTransactionCreateInstruction(
            multisig = multisig,
            transaction = madeUp("a vault transaction"),
            creator = MADE_UP_WALLET,
            rentPayer = MADE_UP_WALLET,
            args = VaultTransactionCreateArgs(
                vaultIndex = 0u,
                ephemeralSigners = 0u,
                transactionMessage = vaultMessage,
                memo = null,
            ),
        ),
        proposalCreateInstruction(
            multisig = multisig,
            proposal = madeUp("a proposal"),
            creator = MADE_UP_WALLET,
            rentPayer = MADE_UP_WALLET,
            transactionIndex = 1uL,
            draft = false,
        ),
    )
}

/** Enough lines to scroll: two dangers, a long memo and ten small transfers. */
private fun manyLines(): List<TransactionInstruction> = buildList {
    add(unlimitedPermission())
    // System Assign (1): the account of the wallet would belong to another program.
    add(
        TransactionInstruction(
            SystemProgram.PROGRAM_ID,
            listOf(AccountMeta(MADE_UP_WALLET, isSigner = true, isWritable = true)),
            littleEndian(36) { putInt(1).put(madeUp("a program nobody knows").bytes) },
        ),
    )
    add(
        MemoProgram.publishMemo(
            MADE_UP_WALLET,
            "This note is written by whoever made the transaction, not by your wallet: here it goes on and on, " +
                "far longer than a line of the screen, to see how the sheet cuts and wraps it.",
        ),
    )
    repeat(10) { add(send(LAMPORTS_PER_SOL / 1000 * (it + 1), "friend number $it")) }
}
