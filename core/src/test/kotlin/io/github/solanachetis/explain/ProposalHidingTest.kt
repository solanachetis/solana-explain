package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.ConfigAction
import io.github.solanachetis.explain.generated.squads.types.Period
import io.github.solanachetis.explain.generated.squads.types.ProposalVoteArgs
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.generated.token.types.AuthorityType
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.squads.VaultMessage
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ways a proposal could try to hide what it does. */
class ProposalHidingTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val multisig = key(4)
    private val vault = vaultOf(multisig)
    private val foreign = key(77)
    private val attacker = key(66)
    private val account = key(2)
    private val account2 = key(3)
    private val none = emptyList<SolanaPublicKey>()
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val table = VaultMessage.FROM_LOOKUP_TABLE

    private fun create(message: ByteArray, of: SolanaPublicKey = multisig) = Squads.VaultTransactionCreate(
        of, key(41), key(5), key(5), system, VaultTransactionCreateArgs(0u, 0u, message, null),
    ).toInstruction()

    private fun batchAdd(message: ByteArray, of: SolanaPublicKey = multisig) =
        Squads.BatchAddTransaction(of, key(20), key(21), key(22), key(5), key(5), system, 0u, message).toInstruction()

    private fun both(message: ByteArray, of: SolanaPublicKey = multisig) = listOf(create(message, of), batchAdd(message, of))
    private fun check(vararg ixs: TransactionInstruction) = TransactionGuard.check(ixs.toList(), me)
    private fun actions(alerts: List<Alert>) = alerts.map { it.action }

    private fun tokenBatch(vararg ixs: TransactionInstruction) = TransactionInstruction(
        token, ixs.flatMap { it.accounts },
        ixs.fold(byteArrayOf(-1)) { d, ix -> d + byteArrayOf(ix.accounts.size.toByte(), ix.data.size.toByte()) + ix.data },
    )

    /**
     * A message with one instruction, loading one account from a lookup table. In [accounts], [table] stands for that
     * loaded account (on chain: any address of the table, a second copy of a signer included).
     */
    private fun withTable(signers: List<SolanaPublicKey>, program: SolanaPublicKey, accounts: List<SolanaPublicKey>, data: ByteArray): ByteArray {
        val keys = (signers + accounts.filter { it !== table } + program).distinctBy { it.base58() }
        fun index(k: SolanaPublicKey) = if (k === table) keys.size else keys.indexOfFirst { it.base58() == k.base58() }
        return byteArrayOf(signers.size.toByte(), signers.size.toByte(), 0, keys.size.toByte()) +
            keys.fold(ByteArray(0)) { a, k -> a + k.bytes } +
            byteArrayOf(1, index(program).toByte(), accounts.size.toByte()) + accounts.map { index(it).toByte() }.toByteArray() +
            byteArrayOf(data.size.toByte(), 0) + data +
            byteArrayOf(1) + key(50).bytes + byteArrayOf(0, 1, 0)
    }

    private fun approve(owner: SolanaPublicKey, source: SolanaPublicKey = account) =
        Token.Approve(source, attacker, owner, ULong.MAX_VALUE, none).toInstruction()

    private fun batchData(inner: TransactionInstruction) =
        byteArrayOf(-1, inner.accounts.size.toByte(), inner.data.size.toByte()) + inner.data

    // ---------- R23: a lookup-table copy of my address is still me ----------

    /** One hidden action: [alerts] is exactly it, about the vault or (with [wallet]) about my own wallet. */
    private fun assertHidden(level: Level, action: String, program: SolanaPublicKey, accounts: (SolanaPublicKey) -> List<SolanaPublicKey>, data: ByteArray) {
        for (ix in both(withTable(listOf(vault), program, accounts(vault), data))) {
            val alerts = check(ix)
            // Read as written, the address from a table may add a lesser line.
            assertEquals(action, alerts.last().action, alerts.toString())
            assertEquals(level, alerts.last().level)
            assertTrue(alerts.all { it.inVault }, alerts.toString())
            assertTrue(alerts.dropLast(1).all { it.level < Level.DANGER }, alerts.toString())
        }
        for (ix in both(withTable(listOf(vault, me), program, accounts(me), data))) {
            val alerts = check(ix)
            // The vault's side may add a lesser line about the address it cannot name.
            assertEquals("squads.vault.yourSignature", alerts.first().action, alerts.toString())
            val mine = alerts.single { it.action == action && !it.inVault }
            assertEquals(level, mine.level)
            assertTrue(alerts.all { it === mine || it.level < Level.DANGER || it.action == action }, alerts.toString())
            assertEquals(false, alerts.last().inVault)
        }
    }

    @Test
    fun `an unlimited approve by a table copy of the owner is danger`() {
        // In a batch, the signing copy goes after the accounts of the instructions, where both programs ignore it.
        assertHidden(Level.DANGER, "approve.unlimited", token, { listOf(account, attacker, table, it) }, batchData(approve(vault)))
        assertHidden(Level.DANGER, "approve.unlimited", token, { listOf(account, attacker, table, it) }, approve(vault).data)
    }

    @Test
    fun `an ownership change by a table copy of the owner is danger`() {
        val give = Token.SetAuthority(account, vault, AuthorityType.ACCOUNT_OWNER, attacker, none).toInstruction()
        assertHidden(Level.DANGER, "auth.owner.given", token, { listOf(account, table, it) }, batchData(give))
    }

    @Test
    fun `assigning, allocating and sending from a table copy are seen`() {
        assertHidden(Level.DANGER, "assign.mine", system, { listOf(table, it) }, byteArrayOf(1, 0, 0, 0) + attacker.bytes)
        assertHidden(Level.DANGER, "sys.allocate", system, { listOf(table, it) }, byteArrayOf(8, 0, 0, 0) + ByteArray(8) { 9 })
        val send = byteArrayOf(2, 0, 0, 0) + ByteArray(8) { if (it == 4) 9 else 0 }
        assertHidden(Level.INFO, "sol.send", system, { listOf(table, attacker, it) }, send)
    }

    @Test
    fun `a destination or new owner from a table is never taken for me`() {
        val close = Token.CloseAccount(account, attacker, vault, none).toInstruction()
        val unwrap = Token.UnwrapLamports(account, attacker, vault, null, none).toInstruction()
        val keep = Token.SetAuthority(account, vault, AuthorityType.ACCOUNT_OWNER, vault, none).toInstruction()
        fun line(accounts: List<SolanaPublicKey>, data: ByteArray) =
            check(create(withTable(listOf(vault), token, accounts, data))).single()
        assertEquals("close.elsewhere", line(listOf(account, table, vault), close.data).action)
        assertEquals("unwrap.elsewhere", line(listOf(account, table, vault), unwrap.data).action)
        // SetAuthority carries the new owner in its data: a table cannot stand for it.
        assertEquals("auth.kept", line(listOf(account, vault), keep.data).action)
    }

    @Test
    fun `with nothing found and accounts from a table, the proposal is unchecked`() {
        val ix = withTable(listOf(vault), token, listOf(account, attacker, table), approve(vault).data)
        for (proposal in both(ix)) {
            val alert = check(proposal).single()
            assertEquals("squads.vault.tableUnchecked", alert.action)
            assertEquals(Level.UNCHECKED, alert.level)
        }
    }

    // ---------- token batches: each instruction on its own ----------

    @Test
    fun `my loss in a batch is not merged with the vault's`() {
        val pairs = listOf(
            Token.TransferChecked(account, usdc, attacker, vault, 5_000_000uL, 6u, none).toInstruction() to
                Token.TransferChecked(account2, usdc, attacker, me, 5_000_000uL, 6u, none).toInstruction(),
            Token.BurnChecked(account, usdc, vault, 5_000_000uL, 6u, none).toInstruction() to
                Token.BurnChecked(account2, usdc, me, 5_000_000uL, 6u, none).toInstruction(),
        )
        for ((theirs, mine) in pairs) {
            val alerts = check(create(VaultMessage.compile(vault, listOf(tokenBatch(theirs, mine))).encode()))
            assertEquals(3, alerts.size, alerts.toString())
            assertEquals(listOf(true, false), alerts.drop(1).map { it.inVault })
        }
    }

    @Test
    fun `two identical instructions of a batch are both said`() {
        val send = Token.TransferChecked(account, usdc, attacker, vault, 5_000_000uL, 6u, none).toInstruction()
        val alerts = check(create(VaultMessage.compile(vault, listOf(tokenBatch(send, send))).encode()))
        assertEquals(listOf("transfer.checked", "transfer.checked"), actions(alerts))
    }

    @Test
    fun `a broken batch in a proposal is told as the vault's`() {
        val whole = batchData(approve(vault))
        val broken = TransactionInstruction(token, approve(vault).accounts, whole + byteArrayOf(9))
        val alerts = check(create(VaultMessage.compile(vault, listOf(broken)).encode()))
        assertEquals(listOf("approve.unlimited", "token.batch.unreadable"), actions(alerts))
        assertTrue(alerts.all { it.inVault && it.message.startsWith("If approved, the vault: ") }, alerts.toString())
    }

    // ---------- R24: the vault not found ----------

    @Test
    fun `with the vault not found, every signer is tried`() {
        // The multisig address comes from the outer transaction's table: the vault cannot be derived.
        val message = VaultMessage.compile(foreign, listOf(approve(vault))).encode()
        for (ix in both(message, of = table)) {
            val alerts = check(ix)
            assertEquals(listOf("squads.vault.notFound", "approve.unlimited"), actions(alerts), alerts.toString())
            assertEquals(Level.DANGER, alerts.last().level)
        }
    }

    @Test
    fun `with the vault not found, nothing is never said`() {
        val fees = TransactionInstruction(
            SolanaPublicKey.from("ComputeBudget111111111111111111111111111111"), emptyList(), byteArrayOf(2, 0, 0, 0, 0),
        )
        assertEquals(listOf("squads.vault.notFound"), actions(check(create(VaultMessage.compile(foreign, listOf(fees)).encode()))))
    }

    @Test
    fun `nested proposals with many signers and no vault are opened once each`() {
        val signers = List(12) { key(100 + it) }
        fun message(ix: TransactionInstruction): ByteArray {
            val all = TransactionInstruction(token, signers.map { AccountMeta(it, true, false) }, byteArrayOf(17))
            return VaultMessage.compile(foreign, listOf(all, ix)).encode()
        }
        var ix = approve(signers[11])
        repeat(3) { ix = create(message(ix), of = table) }
        val start = System.nanoTime()
        val alerts = check(create(message(ix), of = table))
        assertTrue(System.nanoTime() - start < 2_000_000_000)
        assertEquals(1, alerts.count { it.action == "approve.unlimited" }, alerts.toString())
        assertEquals(4, alerts.count { it.action == "squads.vault.notFound" }, alerts.toString())
    }

    // ---------- R26: declared counts ----------

    private fun allocated(block: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val thread = @Suppress("DEPRECATION") Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(thread)
        block()
        return bean.getThreadAllocatedBytes(thread) - before
    }

    @Test
    fun `a huge declared count is unreadable without being allocated`() {
        // 20,000,000: large, but small enough to be allocated here, so that the measure sees it.
        val huge = byteArrayOf(0, 0x2D, 0x31, 1)
        val createV2 = Squads.MultisigCreateV2(key(20), key(21), multisig, key(22), me, system, null, 1u, emptyList(), 0u, null, null)
            .toInstruction()
        val limit = Squads.MultisigAddSpendingLimit(
            multisig, me, key(33), me, system, key(34), 0u, usdc, 5uL, Period.DAY, none, none, null,
        ).toInstruction()
        fun config(vararg actions: ConfigAction) =
            Squads.ConfigTransactionCreate(multisig, key(30), me, me, system, actions.toList(), null).toInstruction()
        val spending = config(ConfigAction.AddSpendingLimit(key(34), 0u, usdc, 5uL, Period.DAY, none, none))
        // The instruction and where one of its counts is written.
        val cases = listOf(
            createV2 to 11,
            limit to 82, limit to 86,
            config() to 8,
            spending to 12 + 75, spending to 12 + 79,
        )
        for ((ix, at) in cases) {
            val data = ix.data.copyOf().also { huge.copyInto(it, at) }
            val crafted = TransactionInstruction(ix.programId, ix.accounts, data)
            var alerts = emptyList<Alert>()
            val bytes = allocated { alerts = check(crafted) }
            assertEquals(listOf("squads.unreadable"), actions(alerts), "count at $at")
            assertTrue(bytes < 20_000_000, "count at $at: $bytes bytes allocated")
        }
        // Counts that fit are still read.
        assertEquals(listOf("proposed.addSpendingLimit"), actions(check(spending)))
        assertEquals(listOf("squads.direct"), actions(check(limit)))
    }

    // ---------- sentences ----------

    private fun sentence(ix: TransactionInstruction, texts: GuardTexts) = TransactionGuard.check(listOf(ix), me, texts).single()

    @Test
    fun `a yes vote is unchecked`() {
        val vote = Squads.ProposalApprove(multisig, me, key(31), ProposalVoteArgs(null)).toInstruction()
        assertEquals(Level.UNCHECKED, sentence(vote, GuardTexts.EN).level)
        assertEquals("Votes YES on a proposal. What it does is not shown here: check it before voting.", sentence(vote, GuardTexts.EN).message)
        assertEquals(
            "Vote OUI à une proposition. Ce qu'elle fait n'est pas montré ici : vérifie-la avant de voter.",
            sentence(vote, GuardTexts.FR).message,
        )
    }

    @Test
    fun `a buffered transaction is not said to be absent`() {
        val ix = Squads.VaultTransactionCreateFromBuffer(
            multisig, key(41), me, me, system, key(42), me, VaultTransactionCreateArgs(0u, 0u, ByteArray(6), null),
        ).toInstruction()
        assertTrue("content was stored in a buffer and is not checked here" in sentence(ix, GuardTexts.EN).message)
        assertTrue("n'est pas vérifié ici" in sentence(ix, GuardTexts.FR).message)
    }

    @Test
    fun `a draft proposal is not yet open to votes`() {
        val draft = Squads.ProposalCreate(multisig, key(31), me, key(5), system, 1uL, true).toInstruction()
        val alert = sentence(draft, GuardTexts.EN)
        assertEquals("squads.proposal.create", alert.action)
        assertTrue(alert.message.startsWith("Creates a draft proposal: members can vote on it once it is activated."), alert.message)
        assertTrue(sentence(draft, GuardTexts.FR).message.startsWith("Crée une proposition en brouillon"))
    }
}
