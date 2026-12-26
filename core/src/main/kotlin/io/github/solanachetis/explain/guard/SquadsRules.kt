// Squads v4: multisig changes, and the vault proposals opened to check what they would do.
package io.github.solanachetis.explain.guard

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.ConfigAction
import io.github.solanachetis.explain.generated.squads.types.Member
import io.github.solanachetis.explain.generated.squads.types.Period
import io.github.solanachetis.explain.squads.VaultMessage

// A proposal can hold a proposal that holds a proposal…: stop opening them before the stack runs out.
private const val MAX_VAULT_DEPTH = 4

internal fun Run.squadsRules(ix: TransactionInstruction, me: SolanaPublicKey, out: Findings) {
    val s = parseSquads(ix) ?: return out.say(Level.WARNING, "squads.unreadable")
    // Every type is listed, so that a new generated one does not compile until someone decides what it says.
    when (s) {
        is Squads.MultisigCreateV2 -> {
            out.say(Level.INFO, "squads.create", s.threshold, s.members.size)
            s.configAuthority?.takeUnless { it.same(me) }?.let {
                out.say(Level.DANGER, "squads.create.configAuthority", short(it))
            }
            if (s.members.none { it.key.same(me) }) out.say(Level.WARNING, "squads.create.notMember")
            if (s.threshold.toInt() == 1 && s.members.size > 1) out.say(Level.WARNING, "squads.create.oneVote", s.members.size)
        }
        is Squads.ConfigTransactionCreate ->
            if (s.actions.isEmpty()) out.say(Level.INFO, "proposed.nothing") else s.actions.forEach { proposed(it, me, out) }
        is Squads.VaultTransactionCreate -> vaultMessage(s.args.transactionMessage, s.multisig, s.args.vaultIndex, out)
        // The vault index is in the batch account, not in this instruction.
        is Squads.BatchAddTransaction -> vaultMessage(s.transactionMessage, s.multisig, null, out)
        // The message was written to a buffer account by earlier transactions.
        is Squads.VaultTransactionCreateFromBuffer -> out.say(Level.UNCHECKED, "squads.vault.fromBuffer")
        is Squads.MultisigAddMember -> direct(s.configAuthority, tx.phrase("squads.direct.addMember", member(s.newMember)), out)
        is Squads.MultisigRemoveMember -> direct(s.configAuthority, tx.phrase("squads.direct.removeMember", who(s.oldMember, me, out)), out)
        is Squads.MultisigChangeThreshold -> direct(s.configAuthority, tx.phrase("squads.direct.changeThreshold", s.newThreshold), out)
        is Squads.MultisigSetTimeLock -> direct(s.configAuthority, tx.phrase("squads.direct.setTimeLock", s.timeLock), out)
        is Squads.MultisigSetConfigAuthority -> direct(s.configAuthority, tx.phrase("squads.direct.setConfigAuthority", short(s.configAuthorityArg)), out)
        is Squads.MultisigAddSpendingLimit -> direct(
            s.configAuthority,
            tx.phrase(
                "squads.direct.addSpendingLimit", s.members.size, limit(s.amount, s.mint), period(s.period),
                if (s.destinations.isEmpty()) tx.t("proposed.anyAddress") else "",
            ),
            out,
        )
        is Squads.MultisigRemoveSpendingLimit -> direct(s.configAuthority, tx.phrase("squads.direct.removeSpendingLimit", who(s.rentCollector, me, out)), out)
        is Squads.MultisigSetRentCollector -> direct(s.configAuthority, tx.phrase("squads.direct.setRentCollector", s.rentCollector?.let(::short) ?: tx.t("nobody")), out)
        // A yes counts towards running something this transaction does not show.
        is Squads.ProposalApprove -> out.say(Level.UNCHECKED, "squads.approve")
        is Squads.ProposalReject -> out.say(Level.INFO, "squads.reject")
        is Squads.ProposalCancel, is Squads.ProposalCancelV2 -> out.say(Level.INFO, "squads.cancel")
        // What it runs was decided (and could be checked) when it was proposed; it is not in this transaction.
        is Squads.VaultTransactionExecute, is Squads.ConfigTransactionExecute, is Squads.BatchExecuteTransaction ->
            out.say(Level.UNCHECKED, "squads.execute")
        is Squads.SpendingLimitUse -> {
            val mint = s.mint
            // Without a mint account, the program moves SOL.
            val amount = if (mint == null) sol(s.amount) else tokens(s.amount, mint, s.decimals.toInt())
            // Fine when it ends up with the reader, the vault it comes from or the member who spends it.
            val owners = listOf(me, s.vault, s.member)
            val open = if (mint == null) owners.map { leftOpen(s.destination, it, out) }.takeIf { null !in it }?.first() else null
            if (open == null) out.say(Level.INFO, "squads.spendingLimitUse", amount, short(s.destination))
            else out.say(
                Level.WARNING, if (open.certain) "squads.spendingLimitUse.open" else "squads.spendingLimitUse.maybe",
                amount, short(s.destination), programName(open.program), action = "squads.spendingLimitUse",
            )
        }
        // Steps that move nothing but the SOL deposit of the accounts they create or close.
        is Squads.ProposalCreate -> out.say(
            Level.INFO, if (s.draft) "squads.proposal.create.draft" else "squads.proposal.create", who(s.rentPayer, me, out),
            action = "squads.proposal.create",
        )
        is Squads.ProposalActivate -> out.say(Level.INFO, "squads.proposal.activate")
        is Squads.BatchCreate -> out.say(Level.INFO, "squads.batch.create", who(s.rentPayer, me, out))
        is Squads.TransactionBufferCreate -> out.say(Level.INFO, "squads.buffer.create", who(s.rentPayer, me, out))
        is Squads.TransactionBufferExtend -> out.say(Level.INFO, "squads.buffer.extend")
        is Squads.TransactionBufferClose -> out.say(Level.INFO, "squads.buffer.close", who(s.creator, me, out))
        // The program only accepts the rent collector the multisig has set.
        is Squads.ConfigTransactionAccountsClose -> closed(s.rentCollector, me, out)
        is Squads.VaultTransactionAccountsClose -> closed(s.rentCollector, me, out)
        is Squads.VaultBatchTransactionAccountClose -> closed(s.rentCollector, me, out)
        is Squads.BatchAccountsClose -> closed(s.rentCollector, me, out)
        // The settings of the Squads program itself, and the retired way to create a multisig.
        is Squads.ProgramConfigInit, is Squads.ProgramConfigSetAuthority, is Squads.ProgramConfigSetMultisigCreationFee,
        is Squads.ProgramConfigSetTreasury, is Squads.MultisigCreate,
        -> out.say(Level.UNCHECKED, "squads.unexplained")
    }
}

/** Opens the message of a vault transaction: the vault is the "wallet" of the instructions in it. */
private fun Run.vaultMessage(bytes: ByteArray, multisig: SolanaPublicKey, vaultIndex: UByte?, out: Findings) {
    val message = if (out.depth < MAX_VAULT_DEPTH) runCatching { VaultMessage.decode(bytes) }.getOrNull() else null
    if (message == null) return out.say(Level.WARNING, "squads.vault.unreadable")
    // The usual place of the vault. A message without any account has nothing to open: it fails here.
    val first = message.accountKeys.first()
    val found = vaults.find(multisig, vaultIndex, message.signers)
    val walletSigns = message.signers.any { it.same(wallet) }
    if (found == null) out.sayAboutProposal(Level.WARNING, "squads.vault.notFound")
    if (walletSigns) out.sayAboutProposal(Level.WARNING, "squads.vault.yourSignature")
    // Not found: every signer may be the vault. With none at all, the first account stands for it.
    val vaults = when {
        found != null -> listOf(found)
        message.signers.isEmpty() -> listOf(first)
        else -> message.signers.filterNot { it.same(wallet) }
    }
    val readers = Readers(vaults, first, walletSigns)
    val before = out.alerts.size
    inOrder(message.instructions) { _, ix ->
        instruction(ix, readers, out)
        emptyList<Unit>()
    }
    val fromTable = message.instructions.any { ix ->
        ix.programId.same(VaultMessage.FROM_LOOKUP_TABLE) ||
            ix.accounts.any { it.publicKey.same(VaultMessage.FROM_LOOKUP_TABLE) }
    }
    when {
        message.instructions.isEmpty() -> out.say(Level.INFO, "squads.vault.empty")
        out.alerts.size != before -> Unit
        fromTable -> out.say(Level.UNCHECKED, "squads.vault.tableUnchecked")
        // Without the vault, finding nothing means nothing.
        found != null -> out.say(Level.INFO, "squads.vault.nothing")
    }
}

private fun Run.closed(rentCollector: SolanaPublicKey, me: SolanaPublicKey, out: Findings) =
    out.say(Level.INFO, "squads.close", who(rentCollector, me, out))

/** A change proposed to the members: it still needs their votes. */
private fun Run.proposed(action: ConfigAction, me: SolanaPublicKey, out: Findings) = when (action) {
    is ConfigAction.AddMember -> out.say(Level.WARNING, "proposed.addMember", member(action.newMember))
    is ConfigAction.RemoveMember -> out.say(Level.WARNING, "proposed.removeMember", who(action.oldMember, me, out))
    is ConfigAction.ChangeThreshold -> out.say(Level.WARNING, "proposed.changeThreshold", action.newThreshold)
    is ConfigAction.SetTimeLock ->
        if (action.newTimeLock == 0u) out.say(Level.WARNING, "proposed.removeTimeLock")
        else out.say(Level.INFO, "proposed.timeLock", action.newTimeLock)
    is ConfigAction.AddSpendingLimit -> out.say(
        Level.WARNING,
        "proposed.addSpendingLimit", action.members.size, limit(action.amount, action.mint), period(action.period),
        if (action.destinations.isEmpty()) tx.t("proposed.anyAddress") else "",
    )
    is ConfigAction.RemoveSpendingLimit -> out.say(Level.INFO, "proposed.removeSpendingLimit")
    is ConfigAction.SetRentCollector -> out.say(Level.INFO, "proposed.setRentCollector", action.newRentCollector?.let(::short) ?: tx.t("nobody"))
}

/** A change made by the config authority alone: no vote. */
private fun Run.direct(authority: SolanaPublicKey, what: Phrase, out: Findings) =
    out.say(Level.DANGER, "squads.direct", short(authority), what)

private fun Run.member(m: Member) = tx.phrase("member", short(m.key), permissions(m.permissions.mask))
private fun Run.period(p: Period) = tx.t("period.${p.name}")

private fun Run.permissions(mask: UByte): String = listOfNotNull(
    tx.t("perm.propose").takeIf { mask.toInt() and 1 != 0 },
    tx.t("perm.vote").takeIf { mask.toInt() and 2 != 0 },
    tx.t("perm.execute").takeIf { mask.toInt() and 4 != 0 },
).joinToString(" + ").ifEmpty { tx.t("perm.none") }
