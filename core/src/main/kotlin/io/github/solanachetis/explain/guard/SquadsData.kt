// Reading Squads instruction data safely, around the generated parser.
package io.github.solanachetis.explain.guard

import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.runtime.hex
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.instructions.parseSquadsMultisigProgramInstruction
import io.github.solanachetis.explain.littleEndian

// The first 8 data bytes of the two instructions that carry a vault message (generated client).
private const val VAULT_TRANSACTION_CREATE = "30fa4ea8d0e2dad3"
private const val BATCH_ADD_TRANSACTION = "5964e0124546364c"
private val CARRY_A_MESSAGE = listOf(VAULT_TRANSACTION_CREATE, BATCH_ADD_TRANSACTION).map { hex(it).toList() }

/** Whether [ix] carries a vault message, which is then opened. */
internal fun opensProposal(ix: TransactionInstruction) = ix.programId.base58() == SQUADS && ix.data.take(8) in CARRY_A_MESSAGE

/**
 * The generated parser wants every byte read; the program does not
 * (https://github.com/coral-xyz/anchor/blob/v0.32.1/lang/syn/src/codegen/program/handlers.rs uses `deserialize`).
 * So the bytes that the program does not read are cut first: they must not turn a danger into "cannot be read".
 *
 * The parser also allocates a list of the declared size before reading it, and a few bytes can ask for gigabytes: it
 * is only called when every field was found to be there.
 */
internal fun parseSquads(ix: TransactionInstruction): Squads? {
    val length = lengthRead(ix.data) ?: return null
    return parseSquadsMultisigProgramInstruction(TransactionInstruction(ix.programId, ix.accounts, ix.data.copyOf(length)))
}

/** How many bytes of [d] the program reads; null if it is not a known instruction or if some of them are missing. */
private fun lengthRead(d: ByteArray): Int? {
    val layout = LAYOUTS[d.take(8)] ?: return null
    val walk = Walk(d)
    return if (walk.layout()) walk.at else null
}

/** Moves over the fields of [d], after the first 8 bytes. Each step returns false if they are not all there. */
private class Walk(private val d: ByteArray) {
    var at = 8
        private set

    fun skip(size: Int): Boolean {
        if (size > d.size - at) return false
        at += size
        return true
    }

    /** One byte saying whether the value is there (0: no), then the value. */
    fun option(value: () -> Boolean): Boolean = if (d.getOrNull(at)?.toInt() == 0) skip(1) else skip(1) && value()

    fun optionalKey() = option { skip(32) }

    /** A u32 count, then that many items of [size] bytes. Nothing is allocated for them. */
    fun items(size: Int): Boolean {
        val count = count() ?: return false
        return count <= ((d.size - at) / size).toULong() && skip(count.toInt() * size)
    }

    fun memo() = option { items(1) }

    /** Create key, vault index, mint, amount and period, then the members and the destinations. */
    fun spendingLimit() = skip(74) && items(32) && items(32)

    /** The actions of a config transaction. Each one takes at least a byte, so a count too high ends the walk early. */
    fun actions(): Boolean {
        val count = count() ?: return false
        if (count > (d.size - at).toULong()) return false
        return (0 until count.toInt()).all { action() }
    }

    private fun action(): Boolean {
        val tag = d.getOrNull(at)?.toInt()
        return skip(1) && when (tag) {
            0 -> skip(33) // add a member: key, permissions
            1, 5 -> skip(32) // remove a member, remove a spending limit
            2 -> skip(2) // threshold
            3 -> skip(4) // time lock
            4 -> spendingLimit()
            6 -> optionalKey() // rent collector
            else -> false
        }
    }

    private fun count(): ULong? = if (skip(4)) littleEndian(d, at - 4, 4) else null
}

private fun layout(discriminator: String, fields: Walk.() -> Boolean) = hex(discriminator).toList() to fields

/** The fields of each instruction, in the order of the generated client. */
private val LAYOUTS: Map<List<Byte>, Walk.() -> Boolean> = mapOf(
    layout("b8bcc6c3cd7c75d8") { skip(32 + 8 + 32) }, // ProgramConfigInit: authority, creation fee, treasury
    layout("eef224b5208fd84b") { skip(32) }, // ProgramConfigSetAuthority
    layout("65a0f93f9ad7990d") { skip(8) }, // ProgramConfigSetMultisigCreationFee
    layout("6f2ef37590bca26b") { skip(32) }, // ProgramConfigSetTreasury
    layout("7a4d509f54585ac5") { true }, // MultisigCreate
    // MultisigCreateV2: config authority, threshold, members, time lock, rent collector, memo
    layout("32ddc75d28f58be9") { optionalKey() && skip(2) && items(33) && skip(4) && optionalKey() && memo() },
    layout("01dbd76cb8e5d608") { skip(33) && memo() }, // MultisigAddMember: key, permissions
    layout("d975b1d2b691da48") { skip(32) && memo() }, // MultisigRemoveMember
    layout("949a794dd4fe9b48") { skip(4) && memo() }, // MultisigSetTimeLock
    layout("8d2a0f7ea95c3eb5") { skip(2) && memo() }, // MultisigChangeThreshold
    layout("8f5dc78f5ca9c1e8") { skip(32) && memo() }, // MultisigSetConfigAuthority
    layout("30cc4139d2469c4a") { optionalKey() && memo() }, // MultisigSetRentCollector
    layout("0bf29f2a56c55973") { spendingLimit() && memo() }, // MultisigAddSpendingLimit
    layout("e4c6886f7b04b271") { memo() }, // MultisigRemoveSpendingLimit
    layout("9bec57e4894b5127") { actions() && memo() }, // ConfigTransactionCreate
    layout("7292f4bdfc8c2428") { true }, // ConfigTransactionExecute
    layout(VAULT_TRANSACTION_CREATE) { skip(2) && items(1) && memo() }, // vault index, ephemeral signers, message
    layout("f5c9716c253f1d59") { skip(1 + 1 + 32 + 2) && items(1) }, // TransactionBufferCreate: indexes, hash, size, bytes
    layout("11b6d0e48818b266") { true }, // TransactionBufferClose
    layout("e69d433805eef592") { items(1) }, // TransactionBufferExtend
    layout("de36954457f630e7") { skip(2) && items(1) && memo() }, // VaultTransactionCreateFromBuffer
    layout("c208a15799a419ab") { true }, // VaultTransactionExecute
    layout("c28e8d1137b914f8") { skip(1) && memo() }, // BatchCreate: vault index
    layout(BATCH_ADD_TRANSACTION) { skip(1) && items(1) }, // ephemeral signers, message
    layout("ac2cb398157feab4") { true }, // BatchExecuteTransaction
    layout("dc3c49e01e6c4f9f") { skip(8 + 1) }, // ProposalCreate: transaction index, draft
    layout("0b225cf89a1b336a") { true }, // ProposalActivate
    layout("9025a488bcd82af8") { memo() }, // ProposalApprove
    layout("f33e869ce66af687") { memo() }, // ProposalReject
    layout("1b2a7fed26a354cb") { memo() }, // ProposalCancel
    layout("cd29c23ddc8b10f7") { memo() }, // ProposalCancelV2
    layout("1039827fc1149b86") { skip(8 + 1) && memo() }, // SpendingLimitUse: amount, decimals
    layout("50cb54359770bbba") { true }, // ConfigTransactionAccountsClose
    layout("c447bbb00223aaa5") { true }, // VaultTransactionAccountsClose
    layout("8612136a814461f7") { true }, // VaultBatchTransactionAccountClose
    layout("dac407af82660bff") { true }, // BatchAccountsClose
)
