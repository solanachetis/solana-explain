package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which signer of a proposal's message is the vault: it may come anywhere among them. */
class VaultSignerTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val multisig = key(4)
    private val vault = vaultOf(multisig)
    private val foreign = key(77)
    private val attacker = key(66)
    private val account = key(2)
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")

    private fun approve(owner: SolanaPublicKey) =
        Token.Approve(account, attacker, owner, ULong.MAX_VALUE, emptyList()).toInstruction()

    /** A message whose first signer is [first]; the other signers are those of [ixs]. */
    private fun message(first: SolanaPublicKey, vararg ixs: TransactionInstruction) =
        VaultMessage.compile(first, ixs.toList()).encode()

    private fun create(
        message: ByteArray, of: SolanaPublicKey = multisig, index: Int = 0, creator: SolanaPublicKey = key(5),
        memo: String? = null,
    ) = Squads.VaultTransactionCreate(
        of, key(41), creator, creator, system, VaultTransactionCreateArgs(index.toUByte(), 0u, message, memo),
    ).toInstruction()

    private fun batchAdd(message: ByteArray, of: SolanaPublicKey = multisig) =
        Squads.BatchAddTransaction(of, key(20), key(21), key(22), key(5), key(5), system, 0u, message).toInstruction()

    private fun both(message: ByteArray, of: SolanaPublicKey = multisig, index: Int = 0) =
        listOf(create(message, of, index), batchAdd(message, of))

    private fun check(ix: TransactionInstruction) = TransactionGuard.check(listOf(ix), me)
    private fun actions(alerts: List<Alert>) = alerts.map { it.action }

    private fun assertDrain(alerts: List<Alert>) {
        assertEquals(listOf("approve.unlimited"), actions(alerts), alerts.toString())
        assertEquals(Level.DANGER, alerts.single().level)
        assertTrue(alerts.single().inVault)
    }

    @Test
    fun `the vault is found by its address, wherever it is among the signers`() {
        for (of in listOf(multisig, key(8), key(200))) {
            for (index in listOf(0, 1, 3, 255)) {
                val real = vaultOf(of, index)
                // An ephemeral or foreign signer first, the vault second.
                for (ix in both(message(foreign, approve(real)), of, index)) assertDrain(check(ix))
            }
        }
    }

    @Test
    fun `a signer that is not the vault of that index is not taken for it`() {
        val alerts = check(create(message(foreign, approve(vaultOf(multisig, 3))), index = 2))
        assertEquals(listOf("squads.vault.notFound", "approve.unlimited"), actions(alerts))
        assertEquals(Level.WARNING, alerts.first().level)
    }

    @Test
    fun `with no vault among the signers, it says so and checks with the first one`() {
        for (ix in both(message(foreign, approve(foreign)))) {
            val alerts = check(ix)
            assertEquals(listOf("squads.vault.notFound", "approve.unlimited"), actions(alerts))
            assertEquals(listOf(Level.WARNING, Level.DANGER), alerts.map { it.level })
        }
    }

    // ---------- my own signature in a proposal (R22) ----------

    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }

    /** The line about the approve on my own account, in both languages. */
    private fun assertMyDrain(ix: TransactionInstruction) {
        val expected = listOf(
            GuardTexts.EN to "If this proposal is run with your signature, your wallet: " +
                "Lets ${short(attacker)} spend ALL the tokens of ${short(account)}, with no limit, without asking you again.",
            GuardTexts.FR to "Si cette proposition est exécutée avec ta signature, ton wallet : " +
                "Permet à ${short(attacker)} de dépenser TOUS les jetons de ${short(account)}, sans limite, sans te redemander.",
        )
        for ((texts, sentence) in expected) {
            val alerts = TransactionGuard.check(listOf(ix), me, texts)
            assertEquals(listOf("squads.vault.yourSignature", "approve.unlimited"), actions(alerts), alerts.toString())
            val drain = alerts.last()
            assertEquals(sentence, drain.message)
            assertEquals(Level.DANGER, drain.level)
            assertEquals(false, drain.inVault)
        }
    }

    @Test
    fun `an approve on my own account inside a proposal is danger`() {
        // My wallet second.
        for (ix in both(message(vault, approve(me)))) assertMyDrain(ix)
        // My wallet first: the vault signs an instruction about which there is nothing to say.
        val fees = TransactionInstruction(
            SolanaPublicKey.from("ComputeBudget111111111111111111111111111111"),
            listOf(AccountMeta(vault, true, true)), byteArrayOf(2, 0, 0, 0, 0),
        )
        for (ix in both(message(me, approve(me), fees))) assertMyDrain(ix)
    }

    @Test
    fun `it is found inside a token batch in a proposal`() {
        val inner = approve(me)
        val batch = TransactionInstruction(
            token, inner.accounts, byteArrayOf(-1, inner.accounts.size.toByte(), inner.data.size.toByte()) + inner.data,
        )
        for (ix in both(message(vault, batch))) assertMyDrain(ix)
    }

    @Test
    fun `it is found from a nested proposal too`() {
        // The inner proposal is made by the vault; only its message asks for my signature.
        val inner = create(message(vault, approve(me)), creator = vault)
        val alerts = check(create(message(vault, inner)))
        assertEquals(listOf("squads.vault.yourSignature", "approve.unlimited"), actions(alerts), alerts.toString())
        val (mine, drain) = alerts
        assertEquals(GuardTexts.EN.t("squads.vault.yourSignature"), mine.message)
        assertEquals(false, mine.inVault)
        assertEquals(Level.DANGER, drain.level)
        assertEquals(false, drain.inVault)
    }

    private fun send(from: SolanaPublicKey) = TransactionInstruction(
        system,
        listOf(AccountMeta(from, true, true), AccountMeta(attacker, false, true)),
        byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (1_000_000_000L shr (8 * it)).toByte() },
    )

    @Test
    fun `SOL sent from my wallet inside a proposal says it leaves my wallet`() {
        val alerts = check(create(message(vault, send(me), send(vault))))
        val mine = alerts.single { it.action == "sol.send" && !it.inVault }
        assertEquals("If this proposal is run with your signature, your wallet: Sends 1 SOL to ${short(attacker)}.", mine.message)
        // What does not list my wallet is not told as my doing.
        val vaults = alerts.single { it.action == "sol.send" && it.inVault }
        assertEquals("If approved, the vault: Sends 1 SOL to ${short(attacker)}.", vaults.message)
        // My wallet reads the vault's payment too, and sees SOL move from another account.
        assertEquals(
            listOf("squads.vault.yourSignature", "sol.move", "sol.send", "sol.send", "sol.move"), actions(alerts), alerts.toString(),
        )
        assertTrue(alerts.last().message.startsWith("If this proposal is run: Moves 1 SOL from "), alerts.last().message)
    }

    @Test
    fun `the same finding from both sides is said once`() {
        val revoke = Token.Revoke(account, me, emptyList()).toInstruction()
        val alerts = check(create(message(vault, revoke)))
        assertEquals(listOf("squads.vault.yourSignature", "revoke"), actions(alerts), alerts.toString())
        // The vault is not among its accounts, so it is told as the wallet's.
        assertEquals(false, alerts.last().inVault)
    }

    @Test
    fun `when my wallet stands for a vault not found, each instruction is checked once, as mine`() {
        for (ix in both(message(me, approve(me)))) {
            val alerts = check(ix)
            assertEquals(
                listOf("squads.vault.notFound", "squads.vault.yourSignature", "approve.unlimited"), actions(alerts),
                alerts.toString(),
            )
            assertEquals(false, alerts.last().inVault)
            assertTrue(alerts.last().message.startsWith("If this proposal is run with your signature"), alerts.last().message)
        }
    }

    @Test
    fun `an ephemeral signer creating its account is no takeover`() {
        val ephemeral = foreign
        val data = ByteArray(52).also { it[4] = 1; token.bytes.copyInto(it, 20) }
        val createAccount = TransactionInstruction(
            system,
            listOf(vault, ephemeral).map { AccountMeta(it, true, true) },
            data,
        )
        for (ix in both(message(ephemeral, createAccount))) {
            val alerts = check(ix)
            assertEquals(listOf("sys.createAccount"), actions(alerts), alerts.toString())
            // Nothing sets it up afterwards: that is what is warned about, not a takeover of the vault.
            assertEquals(Level.WARNING, alerts.single().level)
        }
    }

    // ---------- spare bytes: the program ignores them (R81) ----------

    private fun longer(ix: TransactionInstruction, extra: Int) =
        TransactionInstruction(ix.programId, ix.accounts, ix.data + ByteArray(extra) { 7 })

    @Test
    fun `spare bytes do not hide what the vault would do`() {
        val message = message(vault, approve(vault))
        for (extra in listOf(1, 8)) {
            assertDrain(check(longer(create(message), extra)))
            assertDrain(check(longer(create(message, memo = "rent"), extra)))
            assertDrain(check(longer(batchAdd(message), extra)))
            // After the message, inside the argument that carries it.
            for (ix in both(message + ByteArray(extra))) assertDrain(check(ix))
        }
    }

    @Test
    fun `a declared length longer than what is left is unreadable`() {
        val message = message(vault, approve(vault))
        // Where the message length is written: after the discriminator and the small fields.
        for ((ix, at) in listOf(create(message) to 10, batchAdd(message) to 9)) {
            for (fill in listOf(0x7F, -1)) {
                val data = ix.data.copyOf().also { for (i in at until at + 4) it[i] = fill.toByte() }
                val alerts = check(TransactionInstruction(ix.programId, ix.accounts, data))
                assertEquals(listOf("squads.unreadable"), actions(alerts))
            }
            for (length in 0 until ix.data.size) {
                val alerts = check(TransactionInstruction(ix.programId, ix.accounts, ix.data.copyOf(length)))
                assertEquals(listOf("squads.unreadable"), actions(alerts), "length $length")
            }
        }
    }

    // ---------- bounded ----------

    @Test
    fun `a crafted pile of batch transactions is checked in bounded time`() {
        val none = message(foreign, approve(foreign))
        val ixs = List(400) { batchAdd(none, SolanaPublicKey(ByteArray(32) { i -> if (i < 2) (it shr (8 * i)).toByte() else 9 })) }
        val start = System.nanoTime()
        val alerts = TransactionGuard.check(ixs, me)
        assertTrue(System.nanoTime() - start < 5_000_000_000, "${(System.nanoTime() - start) / 1_000_000} ms")
        // Past the work limit, they are still said and still checked.
        assertEquals(400, alerts.count { it.action == "squads.vault.notFound" })
        assertEquals(400, alerts.count { it.action == "approve.unlimited" })
    }

    @Test
    fun `batch transactions cannot use up the search of a vault transaction`() {
        val junk = List(40) { batchAdd(message(foreign, approve(foreign)), key(100 + it)) }
        val alerts = TransactionGuard.check(junk + create(message(foreign, approve(vault))), me)
        assertDrain(alerts.filter { it.instruction == junk.size })
    }

    // ---------- sentences ----------

    @Test
    fun `the two sentences in english and french`() {
        assertEquals(
            "Cannot tell which account of this proposal is the vault: what is said here about the vault may be wrong.",
            GuardTexts.EN.t("squads.vault.notFound"),
        )
        assertEquals(
            "Impossible de savoir quel compte de cette proposition est le coffre : ce qui est dit ici du coffre peut être faux.",
            GuardTexts.FR.t("squads.vault.notFound"),
        )
        assertEquals(
            "This proposal also uses the signature of your own wallet: running it can act on your own accounts.",
            GuardTexts.EN.t("squads.vault.yourSignature"),
        )
        assertEquals(
            "Cette proposition utilise aussi la signature de ton propre wallet : son exécution peut agir sur tes propres comptes.",
            GuardTexts.FR.t("squads.vault.yourSignature"),
        )
    }
}
