package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.read.TransactionReader
import java.io.ByteArrayOutputStream
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** The network's limits (SIMD-0385, "Transaction Constraints"): what is above them is not read. */
class SizeLimitsTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val memo = SolanaPublicKey.from("MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr")
    private val computeBudget = SolanaPublicKey.from("ComputeBudget111111111111111111111111111111")

    private fun assertRead(bytes: ByteArray, message: Boolean) {
        val explanation = if (message) TransactionExplainer.explainMessage(bytes, me) else TransactionExplainer.explain(bytes, me)
        assertEquals(emptyList(), explanation.lines.filter { it.action == "tx.unreadable" }, "${bytes.size} bytes")
    }

    private fun assertRefused(bytes: ByteArray, message: Boolean) {
        assertFailsWith<IllegalArgumentException> {
            if (message) TransactionReader.readMessage(bytes) else TransactionReader.read(bytes)
        }
        val explanation = if (message) TransactionExplainer.explainMessage(bytes, me) else TransactionExplainer.explain(bytes, me)
        assertEquals("tx.unreadable", explanation.lines.single().action)
    }

    // ---------- legacy and v0: 1232 bytes ----------

    /** A transaction with [signers] signature slots and one memo of [length] bytes, legacy or v0, and its message. */
    private fun memoTransaction(length: Int, signers: Int, v0: Boolean): Pair<ByteArray, ByteArray> {
        val accounts = (1 until signers).map { AccountMeta(key(1 + it), true, false) }
        val instruction = TransactionInstruction(memo, accounts, ByteArray(length) { 'a'.code.toByte() })
        val legacy = LegacyTransaction.compile(me, key(9), listOf(instruction))
        val slots = 1 + 64 * signers
        val message = legacy.copyOfRange(slots, legacy.size)
        if (!v0) return legacy to message
        val versioned = byteArrayOf(-128) + message + byteArrayOf(0) // no lookup table
        return legacy.copyOfRange(0, slots) + versioned to versioned
    }

    /** The memo transaction of exactly [size] bytes, signatures included. */
    private fun sized(size: Int, signers: Int, v0: Boolean): Pair<ByteArray, ByteArray> {
        val length = 500 + size - memoTransaction(500, signers, v0).first.size
        return memoTransaction(length, signers, v0).also { assertEquals(size, it.first.size) }
    }

    @Test
    fun `legacy and v0 are read up to 1232 bytes, signatures included`() {
        for (v0 in listOf(false, true)) for (signers in listOf(1, 3)) {
            val (transaction, message) = sized(1232, signers, v0)
            assertRead(transaction, message = false)
            assertRead(message, message = true)
            val (above, aboveMessage) = sized(1233, signers, v0)
            assertRefused(above, message = false)
            assertRefused(aboveMessage, message = true)
        }
    }

    // ---------- v1: 4096 bytes, 12 signatures, 64 accounts, 64 instructions ----------

    /** A v1 message and its transaction: [signers] signers, [accounts] addresses, one instruction of [program] per [data]. */
    private fun v1(
        signers: Int = 1, accounts: Int = signers + 1, instructions: Int = 1, length: Int = 4, mask: Int = 0,
        program: SolanaPublicKey = memo, data: List<ByteArray> = List(instructions) { ByteArray(length) { 'a'.code.toByte() } },
    ): Pair<ByteArray, ByteArray> {
        val out = ByteArrayOutputStream()
        fun le(value: Long, bytes: Int) = repeat(bytes) { out.write((value shr (8 * it)).toInt() and 0xFF) }
        out.write(byteArrayOf(-127, signers.toByte(), 0, 1))
        le(mask.toLong(), 4)
        out.write(ByteArray(32) { 9 })
        out.write(data.size)
        out.write(accounts)
        val keys = List(accounts - 1) { if (it == 0) me else key(it + 1) } + program
        keys.forEach { out.write(it.bytes) }
        if (mask and 0b11 == 0b11) le(5000, 8)
        for (it in data) {
            out.write(accounts - 1) // program index
            out.write(0) // no account
            le(it.size.toLong(), 2)
        }
        data.forEach { out.write(it) }
        val message = out.toByteArray()
        return message + ByteArray(64 * signers) to message
    }

    private fun assertBoth(forms: Pair<ByteArray, ByteArray>, read: Boolean) {
        val check = if (read) ::assertRead else ::assertRefused
        check(forms.first, false)
        check(forms.second, true)
    }

    @Test
    fun `v1 is read up to 4096 bytes, signatures included`() {
        for (signers in listOf(1, 12)) {
            fun sized(size: Int) = v1(signers, length = 500 + size - v1(signers, length = 500).first.size)
            assertEquals(4096, sized(4096).first.size)
            assertBoth(sized(4096), read = true)
            assertBoth(sized(4097), read = false)
        }
    }

    @Test
    fun `v1 is read up to 12 signatures, 64 accounts and 64 instructions`() {
        assertBoth(v1(signers = 12), read = true)
        assertBoth(v1(signers = 13), read = false)
        assertBoth(v1(accounts = 64), read = true)
        assertBoth(v1(accounts = 65), read = false)
        assertBoth(v1(instructions = 64), read = true)
        assertBoth(v1(instructions = 65), read = false)
    }

    @Test
    fun `the mainnet fixtures are within the limits`() {
        for (name in listOf("pumpfun_v0.b64", "pumpfun_v1.b64")) {
            val bytes = Base64.decode(javaClass.getResource("/mainnet/$name")!!.readText().trim())
            assertRead(bytes, message = false)
        }
    }

    // ---------- R32: v1 bytes that a library without v1 reads as something else ----------

    @Test
    fun `a v1 memo hiding a legacy transfer from a library without v1 is not read`() {
        val transfer = byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (5_000_000_000L shr (8 * it)).toByte() }
        val hidden = byteArrayOf(1, 0, 1, 3) + me.bytes + key(3).bytes + system.bytes + key(9).bytes +
            byteArrayOf(1, 2, 2, 0, 1, 12) + transfer
        assertEquals("sol.send", TransactionExplainer.explainMessage(hidden, me).lines.single().action)
        // 81 01 is a signature count of 129 to such a library: the message it reads starts 129 signatures further.
        val dataStart = v1(length = 0).second.size
        val data = ByteArray(2 + 129 * 64 - dataStart) + hidden
        val (transaction, message) = v1(data = listOf(data))
        assertEquals(hidden.toList(), transaction.copyOfRange(2 + 129 * 64, 2 + 129 * 64 + hidden.size).toList())
        assertRefused(transaction, message = false)
        assertRefused(message, message = true)
    }

    // ---------- v1 fees come from the header only ----------

    @Test
    fun `a ComputeBudget price in a v1 transaction is not a fee`() {
        val limit = byteArrayOf(2) + ByteArray(4) { (1_400_000 shr (8 * it)).toByte() }
        val price = byteArrayOf(3) + ByteArray(8) { if (it == 6) 1 else 0 } // a huge price per compute unit
        val (transaction, _) = v1(program = computeBudget, data = listOf(limit, price))
        assertEquals(listOf("nothing.recognized"), TransactionExplainer.explain(transaction, me).lines.map { it.action })
        // The same instructions in a legacy transaction do set a fee.
        val budget = listOf(limit, price).map { TransactionInstruction(computeBudget, emptyList(), it) }
        val legacy = LegacyTransaction.compile(me, key(9), budget)
        assertEquals(listOf("fee.priority.high"), TransactionExplainer.explain(legacy, me).lines.map { it.action })
    }
}
