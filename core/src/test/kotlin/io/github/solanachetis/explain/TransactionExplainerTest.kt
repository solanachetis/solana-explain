package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.vaultTransactionCreateInstruction
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.approveInstruction
import io.github.solanachetis.explain.generated.token.instructions.revokeInstruction
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.read.ReadTransaction
import io.github.solanachetis.explain.squads.VaultMessage
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TransactionExplainerTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val source = key(2)
    private val delegate = key(66)
    private val multisig = key(4)
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val memoProgram = SolanaPublicKey.from("MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr")
    private val computeBudget = SolanaPublicKey.from("ComputeBudget111111111111111111111111111111")

    private val unlimited = approveInstruction(source, delegate, me, amount = ULong.MAX_VALUE)
    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }
    private fun transaction(vararg ixs: TransactionInstruction) = LegacyTransaction.compile(me, key(9), ixs.toList())
    private fun explain(vararg ixs: TransactionInstruction) = TransactionExplainer.explain(transaction(*ixs), me)
    private fun mainnet(name: String) =
        Base64.getDecoder().decode(javaClass.getResource("/mainnet/$name")!!.readText().trim())

    private fun vaultProposal(message: ByteArray, creator: SolanaPublicKey = me) = vaultTransactionCreateInstruction(
        multisig, key(41), creator, creator,
        VaultTransactionCreateArgs(vaultIndex = 0u, ephemeralSigners = 0u, transactionMessage = message, memo = null),
    )

    /** A vault message with no account at all: it decodes, then the guard fails on it (there is no vault). */
    private val breaksTheGuard = vaultProposal(ByteArray(6))

    // ---------- unreadable bytes ----------

    /** The message of a whole transaction. */
    private fun messageOf(transaction: ByteArray) = if (transaction[0] == 0x81.toByte()) {
        transaction.copyOf(transaction.size - 64 * transaction[1])
    } else {
        transaction.copyOfRange(1 + 64 * transaction[0], transaction.size)
    }

    private fun assertUnreadable(bytes: ByteArray) {
        assertUnreadable(TransactionExplainer.explain(bytes, me))
    }

    private fun assertUnreadable(explanation: Explanation) {
        val line = explanation.lines.single()
        assertEquals("tx.unreadable", line.action)
        assertEquals(-1, line.instruction)
        assertEquals(emptyList(), line.values)
        assertEquals(Level.WARNING, explanation.verdict)
    }

    @Test
    fun `the fourth memo program is read as a memo too`() {
        val v4 = SolanaPublicKey.from("Memo4c2pN8afCj432Lb7RMVKi9PbQnnW7ewFFaV3oAH")
        val line = TransactionExplainer.explain(transaction(TransactionInstruction(v4, emptyList(), "rent".encodeToByteArray())), me)
            .lines.single()
        assertEquals("memo" to Level.INFO, line.action to line.level)
        assertEquals("Writes a public note on the blockchain: \"rent\".", line.text)
    }

    @Test
    fun `garbage bytes give one warning, no exception`() {
        assertUnreadable(byteArrayOf())
        assertUnreadable(byteArrayOf(1, 2, 3))
        for (bytes in listOf(transaction(unlimited), mainnet("pumpfun_v0.b64"), mainnet("pumpfun_v1.b64"))) {
            assertUnreadable(bytes.copyOfRange(0, bytes.size / 2))
        }
    }

    @Test
    fun `every strict prefix of a transaction or of a message is one unreadable warning`() {
        val samples = listOf(transaction(unlimited, revokeInstruction(source, me)), mainnet("pumpfun_v0.b64"), mainnet("pumpfun_v1.b64"))
        for (bytes in samples) {
            for (length in 0 until bytes.size) assertUnreadable(bytes.copyOf(length))
            val message = messageOf(bytes)
            for (length in 0 until message.size) assertUnreadable(TransactionExplainer.explainMessage(message.copyOf(length), me))
        }
    }

    @Test
    fun `no truncated or altered bytes make explain or explainMessage throw`() {
        val samples = listOf(
            transaction(unlimited, revokeInstruction(source, me)),
            mainnet("pumpfun_v0.b64"),
            mainnet("pumpfun_v1.b64"),
        )
        val random = Random(42)
        for (bytes in samples + samples.map(::messageOf)) {
            for (length in 0..bytes.size) {
                TransactionExplainer.explain(bytes.copyOfRange(0, length), me)
                TransactionExplainer.explainMessage(bytes.copyOfRange(0, length), me)
            }
            repeat(3_000) {
                val altered = bytes.copyOf()
                repeat(1 + random.nextInt(4)) { altered[random.nextInt(altered.size)] = random.nextInt().toByte() }
                TransactionExplainer.explain(altered, me)
                TransactionExplainer.explainMessage(altered, me)
            }
        }
    }

    // ---------- findings ----------

    @Test
    fun `unlimited approve is danger with a stable action`() {
        val explanation = explain(unlimited)
        assertEquals(Level.DANGER, explanation.verdict)
        val line = explanation.lines.single()
        assertEquals("approve.unlimited", line.action)
        assertEquals(listOf(short(delegate), short(source)), line.values)
        assertEquals(0, line.instruction)
        assertEquals(Source.READ, line.source)
        assertEquals(SimulationStatus.NOT_RUN, explanation.simulation)
        assertEquals(emptyList(), explanation.balances)
    }

    @Test
    fun `french text`() {
        val explanation = TransactionExplainer.explain(transaction(unlimited), me, Language.FR)
        assertContains(explanation.lines.single().text, "TOUS les jetons")
    }

    @Test
    fun `instructions with nothing to report get one line that promises nothing`() {
        val fees = TransactionInstruction(computeBudget, emptyList(), byteArrayOf(2, 0, 0, 0, 0))
        val none = ReadTransaction(
            "legacy", me, emptyList(), usesLookupTables = false,
            signers = listOf(me), lookups = emptyList(),
        )
        for (explanation in listOf(explain(fees), TransactionExplainer.explain(none, me, GuardTexts.EN))) {
            val line = explanation.lines.single()
            assertEquals("nothing.recognized", line.action)
            assertEquals(-1, line.instruction)
            assertEquals(Level.INFO, explanation.verdict)
            assertEquals("No action on your wallet was recognized in this transaction.", line.text)
        }
        assertEquals(
            "Aucune action sur ton wallet n'a été reconnue dans cette transaction.",
            TransactionExplainer.explain(none, me, GuardTexts.FR).lines.single().text,
        )
    }

    // ---------- a wallet that does not sign ----------

    private fun sendSol(from: SolanaPublicKey, to: SolanaPublicKey) = TransactionInstruction(
        system, listOf(AccountMeta(from, true, true), AccountMeta(to, false, true)),
        byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (500_000_000_000L shr (8 * it)).toByte() },
    )

    @Test
    fun `a transaction that another wallet signs is a warning, whatever it does`() {
        val victim = key(20)
        val nothing = TransactionInstruction(computeBudget, emptyList(), byteArrayOf(2, 0, 0, 0, 0))
        for ((ix, others) in listOf(sendSol(victim, delegate) to listOf("sol.move"), nothing to emptyList())) {
            val bytes = LegacyTransaction.compile(victim, key(9), listOf(ix))
            for (explanation in listOf(TransactionExplainer.explain(bytes, me), TransactionExplainer.explainMessage(messageOf(bytes), me))) {
                assertEquals(listOf("wallet.notSigner") + others, explanation.lines.map { it.action })
                assertEquals(Level.WARNING, explanation.verdict)
                val line = explanation.lines.first()
                assertEquals(Level.WARNING, line.level)
                assertEquals(-1, line.instruction)
                assertEquals(
                    "This transaction does not ask for the signature of this wallet (${short(me)}): " +
                        "what it does to the wallet that signs it is not told here.",
                    line.text,
                )
            }
            assertEquals(
                "Cette transaction ne demande pas la signature de ce wallet (${short(me)}) : " +
                    "ce qu'elle fait au wallet qui la signe n'est pas dit ici.",
                TransactionExplainer.explain(bytes, me, Language.FR).lines.first().text,
            )
            assertTrue(TransactionExplainer.explain(bytes, victim).lines.none { it.action == "wallet.notSigner" })
        }
    }

    @Test
    fun `a wallet that signs without paying the fee is not told that it does not sign`() {
        val bytes = LegacyTransaction.compile(key(20), key(9), listOf(sendSol(me, delegate)))
        assertEquals(listOf("sol.send"), TransactionExplainer.explain(bytes, me).lines.map { it.action })
        // It signs even when no instruction names it: the header alone asks for it.
        val header = byteArrayOf(2, 0, 1, 3) + key(20).bytes + me.bytes + system.bytes + key(9).bytes
        val unnamed = byteArrayOf(2) + ByteArray(128) + header + byteArrayOf(0)
        assertEquals(listOf("nothing.recognized"), TransactionExplainer.explain(unnamed, me).lines.map { it.action })
    }

    @Test
    fun `the vault of a proposal is not told that it does not sign`() {
        val vault = vaultOf(key(4))
        val proposal = vaultProposal(VaultMessage.compile(vault, listOf(sendSol(vault, delegate))).encode())
        assertEquals(listOf("sol.send"), explain(proposal).lines.map { it.action })
    }

    // ---------- one instruction that breaks ----------

    @Test
    fun `an instruction that breaks the guard does not hide the others`() {
        val explanation = explain(unlimited, breaksTheGuard, revokeInstruction(source, me))
        assertEquals(listOf("approve.unlimited", "instruction.unreadable", "revoke"), explanation.lines.map { it.action })
        assertEquals(listOf(0, 1, 2), explanation.lines.map { it.instruction })
        assertEquals(Level.WARNING, explanation.lines[1].level)
        assertEquals(Level.DANGER, explanation.verdict)
    }

    @Test
    fun `an inner vault instruction that breaks the guard does not hide the others`() {
        val vault = vaultOf(key(4))
        val send = TransactionInstruction(
            system, listOf(AccountMeta(vault, true, true), AccountMeta(delegate, false, true)),
            byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (1_000_000_000L shr (8 * it)).toByte() },
        )
        val assign = TransactionInstruction(system, listOf(AccountMeta(vault, true, true)), byteArrayOf(1, 0, 0, 0) + delegate.bytes)
        val message = VaultMessage.compile(vault, listOf(send, vaultProposal(ByteArray(6), creator = vault), assign))
        val lines = explain(vaultProposal(message.encode())).lines
        assertEquals(listOf("sol.send", "instruction.unreadable", "assign.mine"), lines.map { it.action })
        assertTrue(lines.all { it.instruction == 0 && it.text.startsWith("If approved, the vault: ") }, lines.toString())
    }

    @Test
    fun `vault proposals nested too deep are reported as unopenable`() {
        var ix = revokeInstruction(source, me)
        val vault = vaultOf(key(4))
        repeat(20) { ix = vaultProposal(VaultMessage.compile(vault, listOf(ix)).encode(), creator = vault) }
        val read = ReadTransaction(
            "legacy", me, listOf(ix), usesLookupTables = false,
            signers = listOf(me), lookups = emptyList(),
        )
        val line = TransactionExplainer.explain(read, me, GuardTexts.EN).lines.single()
        assertEquals("squads.vault.unreadable", line.action)
        assertEquals(Level.WARNING, line.level)
    }

    // ---------- memos are written by whoever built the transaction ----------

    private fun memo(data: ByteArray) = explain(TransactionInstruction(memoProgram, emptyList(), data)).lines.single()

    private fun assertMemo(data: ByteArray, shown: String) {
        val line = memo(data)
        assertEquals("memo", line.action)
        assertEquals(listOf(shown), line.values)
        assertEquals("Writes a public note on the blockchain: \"$shown\".", line.text)
    }

    @Test
    fun `memo line breaks become single spaces`() =
        assertMemo("  Claim\r\n\n\tyour\u2028reward\u2029now\u0000! ".encodeToByteArray(), "Claim your reward now !")

    @Test
    fun `memo cannot hide or reorder characters`() = assertMemo(
        "a\u202Eb\u200Bc\u200Dd\u2066e\uFEFFf\u00ADg\u3164h\uDB40\uDC41i".encodeToByteArray(),
        "a b c d e f g h i",
    )

    @Test
    fun `memo cannot close its own quotes`() =
        assertMemo("ok\". Safe: « yes » “no”".encodeToByteArray(), "ok'. Safe: ' yes ' 'no'")

    @Test
    fun `memo cannot close its own quotes with look-alikes`() =
        assertMemo("a″bˮc〝d〞e❝f❞g".encodeToByteArray(), "a'b'c'd'e'f'g")

    @Test
    fun `memo cannot pile combining marks over other lines`() {
        val acute = "\u0301"
        assertMemo(("a" + acute.repeat(30) + "b" + acute + "\u20DD\u0903" + " c").encodeToByteArray(), "a$acute${acute}b$acute\u20DD c")
    }

    @Test
    fun `long memo is cut at 100 characters`() {
        assertMemo("a".repeat(500).encodeToByteArray(), "a".repeat(100) + "…")
        assertMemo("a".repeat(100).encodeToByteArray(), "a".repeat(100))
        // Counted in characters, so an emoji is never cut in two.
        assertMemo("\uD83D\uDE00".repeat(101).encodeToByteArray(), "\uD83D\uDE00".repeat(100) + "…")
    }

    @Test
    fun `memo with invalid UTF-8 is shown, not thrown`() =
        assertMemo(byteArrayOf('h'.code.toByte(), 0xFF.toByte(), 0xC0.toByte(), 'i'.code.toByte()), "h\uFFFD\uFFFDi")

    // ---------- languages ----------

    @Test
    fun fromTag() {
        for (tag in listOf("fr", "fr-FR", "FR_ca")) assertEquals(Language.FR, Language.fromTag(tag), tag)
        for (tag in listOf("de", "en-US", "fro", "")) assertEquals(Language.EN, Language.fromTag(tag), tag)
    }

    @Test
    fun `custom texts fall back to the English sentence for a missing key`() {
        val templates = GuardTexts.EN.keys.associateWith { "x" }
        fun said(texts: GuardTexts) = TransactionExplainer.explain(transaction(unlimited), me, texts = texts).lines.single()
        val custom = GuardTexts.of("de", templates)
        assertEquals("de", custom.lang)
        assertEquals("x", said(custom).text)
        val partial = GuardTexts.of("de", templates - "approve.unlimited")
        assertEquals(said(GuardTexts.EN), said(partial))
        assertEquals("x", partial.t("revoke"))
        // Sentences that this version does not have, or no longer has, change nothing.
        assertEquals(GuardTexts.EN.keys, GuardTexts.of("de", mapOf("gone" to "x", "approve.unlimited.x.vault" to "{7}")).keys)
    }

    @Test
    fun `an explanation without a line is unchecked`() {
        assertEquals(Level.UNCHECKED, Explanation(emptyList()).verdict)
    }

    @Test
    fun `custom texts cannot ask for a value the sentence does not have`() {
        val templates = GuardTexts.EN.keys.associateWith { "x" } + ("tx.unreadable" to "{0}")
        val error = assertFailsWith<IllegalArgumentException> { GuardTexts.of("de", templates) }
        assertContains(error.message!!, "tx.unreadable")
    }

    @Test
    fun `french and english use the same placeholders`() {
        val placeholder = Regex("\\{\\d}")
        for (key in GuardTexts.EN.keys) {
            // Asking for a template with its own placeholders as values gives the template back.
            val values = Array<Any>(10) { "{$it}" }
            fun used(texts: GuardTexts) = placeholder.findAll(texts.t(key, *values)).map { it.value }.toSet()
            assertEquals(used(GuardTexts.EN), used(GuardTexts.FR), key)
        }
    }
}
