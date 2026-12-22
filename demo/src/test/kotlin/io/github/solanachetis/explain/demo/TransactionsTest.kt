package io.github.solanachetis.explain.demo

import com.solana.publickey.SolanaPublicKey
import io.github.solanachetis.explain.Explanation
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.TransactionExplainer
import io.github.solanachetis.explain.read.TransactionReader
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class TransactionsTest {
    private val me = SolanaPublicKey(ByteArray(32) { 7 })
    private val blockhash = SolanaPublicKey(ByteArray(32) { 9 })

    private fun explain(example: Example): Explanation =
        TransactionExplainer.explain(runBlocking { example.transaction() }, MADE_UP_WALLET)

    private val Explanation.worst get() = lines.maxOf { it.level }

    @Test
    fun `the self transfer is one System transfer of 1,000,000 lamports to the same address and nothing else`() {
        val expected = byteArrayOf(1) + ByteArray(64) + // one signature, still empty
            byteArrayOf(1, 0, 1) + // one signer, no read-only signer, one read-only account (the program)
            byteArrayOf(2) + me.bytes + ByteArray(32) + // the accounts: me, then the System program (all zeros)
            blockhash.bytes +
            byteArrayOf(1) + // one instruction
            byteArrayOf(1, 2, 0, 0, 12) + // program 1, two accounts, both me, 12 bytes of data
            byteArrayOf(2, 0, 0, 0) + byteArrayOf(0x40, 0x42, 0x0F, 0, 0, 0, 0, 0) // transfer, 1,000,000

        assertContentEquals(expected, selfTransfer(me, blockhash))
    }

    @Test
    fun `the self transfer is only information`() {
        val lines = TransactionExplainer.explain(selfTransfer(me, blockhash), me).lines
        assertEquals(listOf(Level.INFO), lines.map { it.level }, lines.toString())
    }

    /** A point of the curve ed25519 is what a private key gives. An address off the curve has none. */
    private fun isOnCurve(address: ByteArray): Boolean {
        val p = BigInteger.TWO.pow(255) - BigInteger.valueOf(19)
        val d = BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(p)
        // 32 bytes, little end first: y, and one bit for the sign of x.
        val y = BigInteger(1, address.reversedArray()).clearBit(255).mod(p)
        // -x² + y² = 1 + d x² y², so x² = (y² - 1) / (d y² + 1): there is a point if that is a square.
        val x2 = (y * y - BigInteger.ONE) * (d * y * y + BigInteger.ONE).mod(p).modInverse(p)
        return x2.mod(p).signum() == 0 || x2.mod(p).modPow(p.shiftRight(1), p) == BigInteger.ONE
    }

    @Test
    fun `nobody can hold a key for the made-up wallet`() {
        // The check itself: the base point of ed25519 is on the curve.
        assertTrue(isOnCurve(byteArrayOf(0x58) + ByteArray(31) { 0x66 }))
        assertFalse(isOnCurve(MADE_UP_WALLET.bytes), MADE_UP_WALLET.base58())
    }

    @Test
    fun `every example is for the made-up wallet alone, with a blockhash of zeros`() = runBlocking {
        for (example in Example.entries) {
            val bytes = example.transaction()
            val read = TransactionReader.read(bytes)
            assertEquals(1, bytes[0].toInt(), "$example: signatures")
            assertContentEquals(ByteArray(64), bytes.copyOfRange(1, 65), "$example: signature")
            assertEquals(MADE_UP_WALLET.base58(), read.feePayer.base58(), "$example: fee payer")
            val signers = read.instructions.flatMap { it.accounts }.filter { it.isSigner }.map { it.publicKey.base58() }
            assertTrue(signers.all { it == MADE_UP_WALLET.base58() }, "$example: $signers")
            // The message starts after the signature: header (3), number of accounts, the accounts, then the blockhash.
            val blockhashAt = 65 + 4 + bytes[68] * 32
            assertContentEquals(ByteArray(32), bytes.copyOfRange(blockhashAt, blockhashAt + 32), "$example: blockhash")
            assertTrue(bytes.size <= 1232, "$example: ${bytes.size} bytes is more than the network takes")
        }
    }

    @Test
    fun `the fee payer can be written to, in the self transfer and in every example`() = runBlocking {
        val all = Example.entries.map { Triple(it.name, it.transaction(), MADE_UP_WALLET) } +
            Triple("self transfer", selfTransfer(me, blockhash), me)
        for ((name, bytes, payer) in all) {
            // Header: signers, then how many of them are read-only. Solana refuses a transaction without a writable one.
            assertTrue(bytes[65] - bytes[66] >= 1, "$name: no writable signer")
            assertEquals(payer.base58(), TransactionReader.read(bytes).feePayer.base58(), "$name: first account")
        }
    }

    @Test
    fun `programs are counted as read-only in the header`() = runBlocking {
        // The Squads example: the wallet signs, then 3 written accounts, then the System and Squads programs.
        val bytes = Example.SQUADS_PROPOSAL.transaction()
        assertContentEquals(byteArrayOf(1, 0, 2, 6), bytes.copyOfRange(65, 69))
    }

    @Test
    fun `plain send is only information`() {
        assertEquals(listOf(Level.INFO), explain(Example.SEND).lines.map { it.level })
    }

    @Test
    fun `unlimited permission is a danger`() {
        assertEquals(listOf(Level.DANGER), explain(Example.UNLIMITED_PERMISSION).lines.map { it.level })
    }

    @Test
    fun `unknown program is not checked`() {
        assertEquals(listOf(Level.UNCHECKED), explain(Example.UNKNOWN_PROGRAM).lines.map { it.level })
    }

    @Test
    fun `squads proposal has lines for the wallet and for the vault`() {
        val lines = explain(Example.SQUADS_PROPOSAL).lines
        assertTrue(lines.any { it.inVault }, lines.toString())
        assertTrue(lines.any { !it.inVault }, lines.toString())
        // The vault was found, and nothing was beyond reading.
        assertFalse(lines.any { it.action.startsWith("squads.vault.") || it.action.endsWith("unreadable") }, lines.toString())
    }

    @Test
    fun `the long example has many lines, dangers, and one very long line`() {
        val lines = explain(Example.MANY_LINES).lines
        assertTrue(lines.size >= 12, "${lines.size}")
        assertEquals(Level.DANGER, explain(Example.MANY_LINES).worst)
        assertTrue(lines.any { it.text.length > 100 }, lines.joinToString("\n") { it.text })
    }
}
