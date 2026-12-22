// Which signer of a proposal's message is the vault. The program lets a message signer be the vault, an ephemeral
// address or any real signer, in any order:
// https://github.com/Squads-Protocol/v4/blob/8c41b259aea113d2160f2581498262e32c440dba/programs/squads_multisig_program/src/utils/executable_transaction_message.rs
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import java.nio.ByteBuffer
import java.security.MessageDigest

// A batch transaction does not say its vault index, so all are tried, each with its most likely bumps: a vault whose
// bump is below 240 (one chance in 65,536) is reported as not found.
private const val BATCH_LOWEST_BUMP = 240
// One check of a transaction computes at most this many addresses for batches (16 searches that find nothing).
// A vault transaction says its index: 256 hashes at most, so those are always searched.
private const val MAX_BATCH_HASHES = 65_536

/**
 * Derives vault addresses, the seeds of `findVaultPda` hashed directly. No curve check: only the address with the
 * canonical bump can sign, so taking another one for the vault would describe an execution that fails.
 */
internal class VaultFinder {
    private val sha256 = MessageDigest.getInstance("SHA-256")
    private val derived = HashMap<String, List<ByteBuffer>>()
    private val programId = SolanaPublicKey.from(SQUADS).bytes
    private var batchHashes = 0

    /** The signer that is the vault [index] of [multisig] (any index when null), or null if none is, or none was found. */
    fun find(multisig: SolanaPublicKey, index: UByte?, signers: List<SolanaPublicKey>): SolanaPublicKey? {
        if (signers.isEmpty()) return null
        val wanted = signers.associateBy { ByteBuffer.wrap(it.bytes) }
        val lowestBump = if (index == null) BATCH_LOWEST_BUMP else 0
        for (i in if (index == null) 0..255 else index.toInt()..index.toInt()) {
            val addresses = addresses(multisig, i, lowestBump) ?: return null
            for (address in addresses) wanted[address]?.let { return it }
        }
        return null
    }

    private fun addresses(multisig: SolanaPublicKey, index: Int, lowestBump: Int): List<ByteBuffer>? {
        val key = "${multisig.base58()} $index $lowestBump"
        derived[key]?.let { return it }
        if (lowestBump == BATCH_LOWEST_BUMP) {
            batchHashes += 256 - lowestBump
            if (batchHashes > MAX_BATCH_HASHES) return null
        }
        return (255 downTo lowestBump).map { bump -> ByteBuffer.wrap(hash(multisig, index, bump)) }.also { derived[key] = it }
    }

    private fun hash(multisig: SolanaPublicKey, index: Int, bump: Int): ByteArray {
        sha256.update("multisig".encodeToByteArray())
        sha256.update(multisig.bytes)
        sha256.update("vault".encodeToByteArray())
        sha256.update(index.toByte())
        sha256.update(bump.toByte())
        sha256.update(programId)
        return sha256.digest("ProgramDerivedAddress".encodeToByteArray())
    }
}
