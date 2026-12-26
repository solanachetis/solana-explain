package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.ConfigAction
import io.github.solanachetis.explain.generated.squads.types.Member
import io.github.solanachetis.explain.generated.squads.types.Period
import io.github.solanachetis.explain.generated.squads.types.Permissions
import io.github.solanachetis.explain.generated.squads.types.ProposalVoteArgs
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.generated.token.instructions.batchInstruction
import io.github.solanachetis.explain.generated.token.types.AuthorityType
import io.github.solanachetis.explain.generated.token.types.BatchDataItem
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoSilentInstructionTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val attacker = key(66)
    private val account = key(2)
    private val mint = key(3)
    private val other = key(9)
    private val multisig = key(4)
    private val vault = vaultOf(key(4))
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val t22 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val computeBudget = SolanaPublicKey.from("ComputeBudget111111111111111111111111111111")
    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }

    private fun check(vararg ixs: TransactionInstruction) = TransactionGuard.check(ixs.toList(), me)
    private fun actions(alerts: List<Alert>) = alerts.map { it.action }
    private fun List<Alert>.one(level: Level, action: String): Alert {
        assertEquals(listOf(action), map { it.action }, toString())
        assertEquals(level, single().level, single().message)
        return single()
    }

    private val approve = Token.Approve(account, attacker, me, ULong.MAX_VALUE, emptyList()).toInstruction()
    private val giveAway =
        Token.SetAuthority(account, me, AuthorityType.ACCOUNT_OWNER, attacker, emptyList()).toInstruction()
    private val transfer = Token.Transfer(account, other, me, 7uL, emptyList()).toInstruction()

    /** The batch layout of both token programs: for each instruction, its account count, data length and data. */
    private fun batch(vararg ixs: TransactionInstruction, programId: SolanaPublicKey = token) = TransactionInstruction(
        programId,
        ixs.flatMap { it.accounts },
        ixs.fold(byteArrayOf(-1)) { data, ix -> data + byteArrayOf(ix.accounts.size.toByte(), ix.data.size.toByte()) + ix.data },
    )

    private fun raw(data: ByteArray, accounts: List<AccountMeta>, programId: SolanaPublicKey = token) =
        TransactionInstruction(programId, accounts, data)

    // ---------- token batches ----------

    @Test
    fun `the batch built here has the generated client's bytes`() {
        val items = listOf(approve, giveAway).map { BatchDataItem(it.accounts.size.toUByte(), it.data) }
        assertContentEquals(batchInstruction(items).data, batch(approve, giveAway).data)
    }

    @Test
    fun `an unlimited approve inside a token batch is danger`() {
        val harmless = Token.SyncNative(account, null).toInstruction()
        for (program in listOf(token, t22)) {
            val alerts = check(harmless, batch(harmless, approve, programId = program))
            assertEquals(1, alerts.one(Level.DANGER, "approve.unlimited").instruction)
        }
    }

    @Test
    fun `an ownership change inside a token batch is danger`() {
        check(batch(giveAway)).one(Level.DANGER, "auth.owner.given")
    }

    @Test
    fun `every inner instruction of a batch is explained`() {
        val alerts = check(batch(transfer, approve, giveAway))
        assertEquals(listOf("transfer", "approve.unlimited", "auth.owner.given"), actions(alerts))
        assertEquals(listOf(short(account), short(other)), alerts[0].values.drop(1))
        assertEquals(listOf(short(attacker), short(account)), alerts[1].values)
        assertEquals(listOf(short(account), short(attacker)), alerts[2].values)
    }

    @Test
    fun `token-2022 extensions are read inside a batch`() {
        val disable = raw(byteArrayOf(34, 1), listOf(AccountMeta(account, false, true), AccountMeta(me, true, false)), t22)
        check(batch(disable, programId = t22)).one(Level.WARNING, "t22.cpiGuard.disabled")
    }

    @Test
    fun `a batch that cannot be read is a warning`() {
        val whole = batch(transfer, approve)
        // Cut anywhere inside the second instruction: the first one stays explained.
        val second = 1 + 2 + transfer.data.size
        for (length in second + 1 until whole.data.size) {
            val alerts = check(raw(whole.data.copyOf(length), whole.accounts))
            assertEquals(listOf("transfer", "token.batch.unreadable"), actions(alerts), "length $length")
            assertEquals(Level.WARNING, alerts.last().level)
        }
        // Fewer accounts than the counts ask for.
        assertEquals(listOf("transfer", "token.batch.unreadable"), actions(check(raw(whole.data, whole.accounts.dropLast(1)))))
        // Refused by both programs: an empty batch, an empty inner instruction, a batch in a batch.
        check(raw(byteArrayOf(-1), emptyList())).one(Level.WARNING, "token.batch.unreadable")
        check(raw(byteArrayOf(-1, 0, 0), emptyList())).one(Level.WARNING, "token.batch.unreadable")
        check(batch(batch(approve))).one(Level.WARNING, "token.batch.unreadable")
        check(batch(batch(approve), programId = t22)).one(Level.WARNING, "token.batch.unreadable")
        // A declared count far above the list.
        check(raw(byteArrayOf(-1, -1, 9) + approve.data, approve.accounts)).one(Level.WARNING, "token.batch.unreadable")
    }

    // ---------- lamports leaving token accounts ----------

    @Test
    fun `unwrapping SOL to me is info, to someone else is a warning`() {
        check(Token.UnwrapLamports(account, me, me, 5uL, emptyList()).toInstruction()).one(Level.INFO, "unwrap.back")
        val away = check(Token.UnwrapLamports(account, attacker, me, null, emptyList()).toInstruction())
            .one(Level.WARNING, "unwrap.elsewhere")
        assertContains(away.message, short(attacker))
        assertContains(away.message, "all the wrapped SOL")
    }

    @Test
    fun `withdrawing spare SOL to me is info, to someone else is a warning`() {
        check(Token.WithdrawExcessLamports(account, me, me, emptyList()).toInstruction()).one(Level.INFO, "lamports.excess.back")
        val away = check(Token.WithdrawExcessLamports(account, attacker, me, emptyList()).toInstruction(t22))
            .one(Level.WARNING, "lamports.excess.elsewhere")
        assertContains(away.message, short(attacker))
    }

    @Test
    fun `signing for a multisig owner counts as my permission`() {
        val ix = Token.Approve(account, attacker, multisig, ULong.MAX_VALUE, listOf(me)).toInstruction()
        check(ix).one(Level.DANGER, "approve.unlimited")
    }

    @Test
    fun `a token account set up in someone else's name is said`() {
        check(Token.InitializeAccount3(account, mint, attacker).toInstruction()).one(Level.WARNING, "account.init.other")
    }

    // ---------- extra bytes (R16) ----------

    private fun longer(ix: TransactionInstruction, extra: Int, programId: SolanaPublicKey = ix.programId) =
        TransactionInstruction(programId, ix.accounts, ix.data + ByteArray(extra) { 7 })

    @Test
    fun `extra trailing bytes do not hide a token instruction`() {
        val checked = Token.ApproveChecked(account, mint, attacker, me, ULong.MAX_VALUE, 6u, emptyList()).toInstruction()
        for (extra in listOf(1, 8)) {
            check(longer(approve, extra)).one(Level.DANGER, "approve.unlimited")
            check(longer(checked, extra)).one(Level.DANGER, "approve.unlimited")
            check(longer(giveAway, extra)).one(Level.DANGER, "auth.owner.given")
            // Token-2022 reads SetAuthority and the instructions without data the same way.
            check(longer(giveAway, extra, t22)).one(Level.DANGER, "auth.owner.given")
            check(longer(Token.CloseAccount(account, attacker, me, emptyList()).toInstruction(t22), extra))
                .one(Level.WARNING, "close.elsewhere")
            check(batch(longer(approve, extra))).one(Level.DANGER, "approve.unlimited")
        }
    }

    @Test
    fun `token-2022 rejects extra bytes after an amount so the instruction stays unreadable`() {
        for (extra in listOf(1, 8)) {
            check(longer(approve, extra, t22)).one(Level.UNCHECKED, "token2022.unreadable")
        }
    }

    // ---------- Token-2022 reallocate ----------

    private fun reallocate(payer: SolanaPublicKey, owner: SolanaPublicKey) = raw(
        byteArrayOf(29, 11, 0),
        listOf(account, payer, system, owner).map { AccountMeta(it, false, false) },
        t22,
    )

    @Test
    fun `paying to enlarge someone else's token account is said`() {
        val alert = check(reallocate(me, attacker)).one(Level.WARNING, "t22.reallocate")
        assertContains(alert.message, short(attacker))
        assertEquals(emptyList(), check(reallocate(other, attacker)))
    }

    @Test
    fun `an unchecked extension could also destroy tokens`() {
        val ix = raw(byteArrayOf(27, 0), emptyList(), t22)
        assertContains(check(ix).single().message, "or destroy them")
        assertContains(TransactionGuard.check(listOf(ix), me, GuardTexts.FR).single().message, "ou les détruire")
    }

    // ---------- System 13: create account, prefunded allowed ----------

    private fun le(value: ULong) = ByteArray(8) { (value shr (8 * it)).toByte() }

    /** Accounts: the new one, then who pays (only when something is paid): the reverse of create account. */
    private fun prefunded(new: SolanaPublicKey, payer: SolanaPublicKey?, owner: SolanaPublicKey, lamports: ULong = 1_500_000_000uL) =
        raw(
            byteArrayOf(13, 0, 0, 0) + le(lamports) + le(165uL) + owner.bytes,
            listOfNotNull(new, payer).map { AccountMeta(it, true, true) },
            system,
        )

    @Test
    fun `create account prefunded reads like create account`() {
        val mine = check(prefunded(account, me, token)).one(Level.WARNING, "sys.createAccount")
        assertContains(mine.message, "Takes 1.5 SOL out of your wallet")
        assertContains(mine.message, short(account))
        val theirs = check(prefunded(account, other, token)).one(Level.INFO, "sys.createAccount")
        assertContains(theirs.message, short(other))
        check(prefunded(me, other, attacker)).one(Level.DANGER, "assign.mine")
        check(prefunded(me, null, attacker, 0uL)).one(Level.DANGER, "assign.mine")
        // Data on the wallet's own account locks its SOL, for whoever makes it their nonce account first.
        check(prefunded(me, other, system)).one(Level.DANGER, "sys.allocate")
        check(prefunded(account, null, attacker, 0uL)).one(Level.UNCHECKED, "sys.createAccount")
    }

    @Test
    fun `create account prefunded names the program my account is handed to`() {
        val alert = check(prefunded(me, other, token)).one(Level.DANGER, "assign.mine")
        assertContains(alert.message, "Hands your account to the program Token:")
    }

    @Test
    fun `create account prefunded with missing bytes or accounts is unreadable`() {
        val whole = prefunded(account, me, token)
        check(raw(whole.data.copyOf(51), whole.accounts, system)).one(Level.WARNING, "system.unreadable")
        check(raw(whole.data, whole.accounts.take(1), system)).one(Level.WARNING, "system.unreadable")
    }

    // ---------- Squads ----------

    private fun message(vararg ixs: TransactionInstruction) = VaultMessage.compile(vault, ixs.toList()).encode()
    private val vaultApprove = Token.Approve(account, attacker, vault, ULong.MAX_VALUE, emptyList()).toInstruction()
    private fun batchAdd(message: ByteArray) =
        Squads.BatchAddTransaction(multisig, key(20), key(21), key(22), me, me, system, 0u, message).toInstruction()
    private fun args(message: ByteArray) = VaultTransactionCreateArgs(0u, 0u, message, null)
    private fun vaultCreate(message: ByteArray) =
        Squads.VaultTransactionCreate(multisig, key(41), me, me, system, args(message)).toInstruction()

    @Test
    fun `a Squads batch transaction is opened`() {
        val alert = check(batchAdd(message(vaultApprove))).one(Level.DANGER, "approve.unlimited")
        assertTrue(alert.message.startsWith("If approved, the vault: "), alert.message)
        check(batchAdd(byteArrayOf(1, 2, 3))).one(Level.WARNING, "squads.vault.unreadable")
        check(batchAdd(message(batch(vaultApprove)))).one(Level.DANGER, "approve.unlimited")
    }

    @Test
    fun `a vault transaction with nothing to report still says something`() {
        val fees = TransactionInstruction(computeBudget, emptyList(), byteArrayOf(2, 0, 0, 0, 0))
        check(vaultCreate(message(fees))).one(Level.INFO, "squads.vault.nothing")
        check(batchAdd(message(fees))).one(Level.INFO, "squads.vault.nothing")
        check(Squads.ConfigTransactionCreate(multisig, key(30), me, me, system, emptyList(), null).toInstruction())
            .one(Level.INFO, "proposed.nothing")
    }

    @Test
    fun `a vault transaction from a buffer is unchecked`() {
        val ix = Squads.VaultTransactionCreateFromBuffer(
            multisig, key(41), me, me, system, key(42), me, args(byteArrayOf(0, 0, 0, 0, 0, 0)),
        ).toInstruction()
        val alert = check(ix).one(Level.UNCHECKED, "squads.vault.fromBuffer")
        assertContains(alert.message, "not checked here")
    }

    @Test
    fun `closing accounts names who receives the SOL`() {
        val close = Squads.VaultTransactionAccountsClose(multisig, key(31), key(32), attacker, system).toInstruction()
        assertContains(check(close).one(Level.INFO, "squads.close").message, short(attacker))
        val limit = Squads.MultisigRemoveSpendingLimit(multisig, me, key(33), attacker, null).toInstruction()
        assertContains(check(limit).one(Level.DANGER, "squads.direct").message, short(attacker))
    }

    // ---------- nothing is silent ----------

    private val limitAction = ConfigAction.RemoveSpendingLimit(key(33))
    private val member = Member(attacker, Permissions(7u))
    private val vote = ProposalVoteArgs(null)

    private val everySquads: List<Squads> = listOf(
        Squads.ProgramConfigInit(key(20), me, system, me, 0uL, attacker),
        Squads.ProgramConfigSetAuthority(key(20), me, attacker),
        Squads.ProgramConfigSetMultisigCreationFee(key(20), me, 1uL),
        Squads.ProgramConfigSetTreasury(key(20), me, attacker),
        Squads.MultisigCreate(me),
        Squads.MultisigCreateV2(key(20), key(21), multisig, key(22), me, system, null, 1u, listOf(member), 0u, null, null),
        Squads.MultisigAddMember(multisig, me, null, null, member, null),
        Squads.MultisigRemoveMember(multisig, me, null, null, attacker, null),
        Squads.MultisigSetTimeLock(multisig, me, null, null, 0u, null),
        Squads.MultisigChangeThreshold(multisig, me, null, null, 1u, null),
        Squads.MultisigSetConfigAuthority(multisig, me, null, null, attacker, null),
        Squads.MultisigSetRentCollector(multisig, me, null, null, attacker, null),
        Squads.MultisigAddSpendingLimit(multisig, me, key(33), me, system, key(34), 0u, mint, 5uL, Period.DAY, listOf(me), emptyList(), null),
        Squads.MultisigRemoveSpendingLimit(multisig, me, key(33), attacker, null),
        Squads.ConfigTransactionCreate(multisig, key(30), me, me, system, listOf(limitAction), null),
        Squads.ConfigTransactionExecute(multisig, me, key(31), key(32), null, null),
        Squads.VaultTransactionCreate(multisig, key(41), me, me, system, args(message(vaultApprove))),
        Squads.TransactionBufferCreate(multisig, key(42), me, me, system, 0u, 0u, ByteArray(32), 6u, ByteArray(6)),
        Squads.TransactionBufferClose(multisig, key(42), me),
        Squads.TransactionBufferExtend(multisig, key(42), me, ByteArray(6)),
        Squads.VaultTransactionCreateFromBuffer(multisig, key(41), me, me, system, key(42), me, args(ByteArray(6))),
        Squads.VaultTransactionExecute(multisig, key(31), key(32), me),
        Squads.BatchCreate(multisig, key(21), me, me, system, 0u, null),
        Squads.BatchAddTransaction(multisig, key(31), key(21), key(22), me, me, system, 0u, message(vaultApprove)),
        Squads.BatchExecuteTransaction(multisig, me, key(31), key(21), key(22)),
        Squads.ProposalCreate(multisig, key(31), me, me, system, 1uL, false),
        Squads.ProposalActivate(multisig, me, key(31)),
        Squads.ProposalApprove(multisig, me, key(31), vote),
        Squads.ProposalReject(multisig, me, key(31), vote),
        Squads.ProposalCancel(multisig, me, key(31), vote),
        Squads.ProposalCancelV2(multisig, me, key(31), system, vote),
        Squads.SpendingLimitUse(multisig, me, key(33), vault, attacker, system, null, null, null, null, 5uL, 9u, null),
        Squads.ConfigTransactionAccountsClose(multisig, key(31), key(32), attacker, system),
        Squads.VaultTransactionAccountsClose(multisig, key(31), key(32), attacker, system),
        Squads.VaultBatchTransactionAccountClose(multisig, key(31), key(21), key(22), attacker, system),
        Squads.BatchAccountsClose(multisig, key(31), key(21), attacker, system),
    )

    /** The Squads instructions again, with every optional field there and every kind of action. */
    private val fullSquads: List<Squads> = listOf(
        ConfigAction.AddMember(member), ConfigAction.RemoveMember(me), ConfigAction.ChangeThreshold(1u), ConfigAction.SetTimeLock(0u),
        ConfigAction.AddSpendingLimit(key(34), 0u, mint, 5uL, Period.DAY, listOf(me, attacker), listOf(attacker)),
        ConfigAction.RemoveSpendingLimit(key(33)), ConfigAction.SetRentCollector(null), ConfigAction.SetRentCollector(attacker),
    ).let { actions ->
        (actions.map(::listOf) + listOf(actions, emptyList())).map {
            Squads.ConfigTransactionCreate(multisig, key(30), me, me, system, it, "rent")
        }
    } + ProposalVoteArgs("rent").let { vote ->
        listOf(
            Squads.ProposalApprove(multisig, me, key(31), vote), Squads.ProposalReject(multisig, me, key(31), vote),
            Squads.ProposalCancel(multisig, me, key(31), vote), Squads.ProposalCancelV2(multisig, me, key(31), system, vote),
        )
    } + listOf(
        Squads.MultisigCreateV2(key(20), key(21), multisig, key(22), me, system, attacker, 1u, listOf(member, member), 0u, attacker, "rent"),
        Squads.MultisigAddMember(multisig, me, me, system, member, "rent"),
        Squads.MultisigRemoveMember(multisig, me, null, null, me, "rent"),
        Squads.MultisigSetTimeLock(multisig, me, null, null, 0u, "rent"),
        Squads.MultisigChangeThreshold(multisig, me, null, null, 1u, "rent"),
        Squads.MultisigSetConfigAuthority(multisig, me, null, null, attacker, "rent"),
        Squads.MultisigSetRentCollector(multisig, me, null, null, null, "rent"),
        Squads.MultisigAddSpendingLimit(
            multisig, me, key(33), me, system, key(34), 0u, mint, 5uL, Period.DAY, listOf(me, attacker), listOf(attacker), "rent",
        ),
        Squads.MultisigRemoveSpendingLimit(multisig, me, key(33), attacker, "rent"),
        Squads.VaultTransactionCreate(
            multisig, key(41), me, me, system, VaultTransactionCreateArgs(0u, 0u, message(vaultApprove), "rent"),
        ),
        Squads.VaultTransactionCreateFromBuffer(
            multisig, key(41), me, me, system, key(42), me, VaultTransactionCreateArgs(0u, 0u, ByteArray(6), "rent"),
        ),
        Squads.BatchCreate(multisig, key(21), me, me, system, 0u, "rent"),
        Squads.ProposalCreate(multisig, key(31), me, me, system, 1uL, true),
        Squads.SpendingLimitUse(multisig, me, key(33), vault, attacker, system, null, null, null, null, 5uL, 9u, "rent"),
    )

    @Test
    fun `spare bytes change nothing of what a Squads instruction says`() {
        for (s in everySquads + fullSquads) {
            val ix = s.toInstruction()
            val alerts = check(ix)
            assertTrue(alerts.isNotEmpty() && alerts.none { it.action in cannotRead }, "$s: $alerts")
            for (spare in listOf(1, 40)) {
                for (fill in listOf(0, 1, 7, -1)) {
                    val longer = TransactionInstruction(ix.programId, ix.accounts, ix.data + ByteArray(spare) { fill.toByte() })
                    assertEquals(alerts, check(longer), "$s with $spare spare bytes of $fill")
                }
            }
        }
    }

    @Test
    fun `a Squads instruction that is cut short is unreadable`() {
        for (s in everySquads + fullSquads) {
            val ix = s.toInstruction()
            for (length in 0 until ix.data.size) {
                val alerts = check(TransactionInstruction(ix.programId, ix.accounts, ix.data.copyOf(length)))
                assertEquals(listOf("squads.unreadable"), alerts.map { it.action }, "$s cut to $length")
            }
        }
    }

    private val none = emptyList<SolanaPublicKey>()

    private val everyToken: List<Token> = listOf(
        Token.InitializeMint(mint, key(20), 6u, me, me),
        Token.InitializeAccount(account, mint, me, key(20)),
        Token.InitializeMultisig(multisig, key(20), 1u, listOf(me)),
        Token.Transfer(account, other, me, 1uL, none),
        Token.Approve(account, attacker, me, 1uL, none),
        Token.Revoke(account, me, none),
        Token.SetAuthority(account, me, AuthorityType.ACCOUNT_OWNER, attacker, none),
        Token.MintTo(mint, account, me, 1uL, none),
        Token.Burn(account, mint, me, 1uL, none),
        Token.CloseAccount(account, attacker, me, none),
        Token.FreezeAccount(account, mint, me, none),
        Token.ThawAccount(account, mint, me, none),
        Token.TransferChecked(account, mint, other, me, 1uL, 6u, none),
        Token.ApproveChecked(account, mint, attacker, me, 1uL, 6u, none),
        Token.MintToChecked(mint, account, me, 1uL, 6u, none),
        Token.BurnChecked(account, mint, me, 1uL, 6u, none),
        Token.InitializeAccount2(account, mint, key(20), me),
        Token.SyncNative(account, null),
        Token.InitializeAccount3(account, mint, me),
        Token.InitializeMultisig2(multisig, 1u, listOf(me)),
        Token.InitializeMint2(mint, 6u, me, me),
        Token.GetAccountDataSize(mint),
        Token.InitializeImmutableOwner(account),
        Token.AmountToUiAmount(mint, 1uL),
        Token.UiAmountToAmount(mint, "1"),
        Token.UnwrapLamports(account, attacker, me, null, none),
        Token.WithdrawExcessLamports(account, attacker, me, none),
        Token.Batch(emptyList()), // built by hand below: the generated builder gives it no account
    )

    /** The only token instructions that may stay quiet when the wallet is the owner or authority, and why. */
    private val harmless = mapOf(
        "InitializeMint" to "creates a brand-new token: nothing of the wallet's exists in it yet",
        "InitializeMint2" to "creates a brand-new token: nothing of the wallet's exists in it yet",
        "InitializeAccount" to "sets up an empty token account in the wallet's own name (another name gets a line)",
        "InitializeAccount2" to "sets up an empty token account in the wallet's own name (another name gets a line)",
        "InitializeAccount3" to "sets up an empty token account in the wallet's own name (another name gets a line)",
        "InitializeMultisig" to "creates a new group of signers: nothing that exists changes hands",
        "InitializeMultisig2" to "creates a new group of signers: nothing that exists changes hands",
        "InitializeImmutableOwner" to "only forbids changing the owner of an account later",
        "SyncNative" to "only updates the recorded amount of a wrapped SOL account to the SOL already in it",
        "GetAccountDataSize" to "only returns a size",
        "AmountToUiAmount" to "only converts a number for display",
        "UiAmountToAmount" to "only converts a number for display",
    )

    private val cannotRead = setOf(
        "instruction.unreadable", "token.unreadable", "token2022.unreadable", "token.batch.unreadable",
        "squads.unreadable", "squads.vault.unreadable",
    )

    private fun generatedTypes(base: Class<*>) =
        base.declaredClasses.filter { base.isAssignableFrom(it) }.map { it.simpleName }.toSet()

    @Test
    fun `every token and squads instruction says something or is on the harmless list`() {
        assertEquals(generatedTypes(Token::class.java), everyToken.map { it.javaClass.simpleName }.toSet())
        assertEquals(generatedTypes(Squads::class.java), everySquads.map { it.javaClass.simpleName }.toSet())
        for (program in listOf(token, t22)) {
            for (t in everyToken) {
                val name = t.javaClass.simpleName
                val ix = if (t is Token.Batch) batch(approve, programId = program) else t.toInstruction(program)
                val alerts = check(ix)
                if (name in harmless) assertEquals(emptyList(), alerts, name)
                else {
                    assertTrue(alerts.isNotEmpty(), "$name says nothing")
                    assertTrue(alerts.none { it.action in cannotRead }, "$name: $alerts")
                }
            }
        }
        for (s in everySquads) {
            val alerts = check(s.toInstruction())
            assertTrue(alerts.isNotEmpty(), "${s.javaClass.simpleName} says nothing")
            assertTrue(alerts.none { it.action in cannotRead }, "${s.javaClass.simpleName}: $alerts")
        }
    }

    @Test
    fun `no program class name reaches the user`() {
        val names = generatedTypes(Squads::class.java)
        for (texts in listOf(GuardTexts.EN, GuardTexts.FR)) {
            for (s in everySquads) {
                for (alert in TransactionGuard.check(listOf(s.toInstruction()), me, texts)) {
                    names.forEach { assertTrue(it !in alert.message && it !in alert.values, "$it in ${alert.message}") }
                }
            }
        }
    }

    @Test
    fun `an instruction that can move nothing does not leave silent`() {
        val harmless = listOf(
            Token.SyncNative(account, null), Token.InitializeImmutableOwner(account),
            Token.InitializeAccount(account, mint, me, other), Token.InitializeAccount2(account, mint, other, me),
            Token.InitializeAccount3(account, mint, attacker), Token.InitializeMint(mint, other, 6u, me, null),
            Token.InitializeMint2(mint, 6u, me, null), Token.InitializeMultisig(account, other, 1u, listOf(me)),
            Token.InitializeMultisig2(account, 1u, listOf(me)), Token.GetAccountDataSize(mint),
            Token.AmountToUiAmount(mint, 1uL), Token.UiAmountToAmount(mint, "1"),
        ).map { it.toInstruction() }
        for (program in listOf(token, t22)) {
            for (ix in harmless) {
                val there = TransactionInstruction(program, ix.accounts, ix.data)
                assertFalse(TransactionGuard.leavesSilent(there, me), "${ix.data.toList()}")
            }
        }
        val revoke = Token.Revoke(account, me, emptyList()).toInstruction()
        val sync = harmless.first()
        val othersTransfer = Token.Transfer(account, other, attacker, 7uL, emptyList()).toInstruction()
        assertFalse(TransactionGuard.leavesSilent(batch(sync, revoke), me))
        assertTrue(TransactionGuard.leavesSilent(othersTransfer, me))
        assertTrue(TransactionGuard.leavesSilent(batch(sync, othersTransfer), me))
        assertFalse(TransactionGuard.leavesSilent(transfer, me))
    }
}
