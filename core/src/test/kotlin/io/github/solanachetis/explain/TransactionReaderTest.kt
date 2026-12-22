package io.github.solanachetis.explain

import io.github.solanachetis.explain.generated.token.instructions.approveInstruction
import io.github.solanachetis.explain.generated.token.instructions.revokeInstruction
import io.github.solanachetis.explain.generated.token.instructions.setAuthorityInstruction
import io.github.solanachetis.explain.generated.token.types.AuthorityType
import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.read.TransactionReader
import io.github.solanachetis.explain.squads.VaultMessage
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransactionReaderTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")

    private fun data(ixs: List<TransactionInstruction>) = ixs.map { it.data.toList() }
    private fun accounts(ixs: List<TransactionInstruction>) = ixs.map { ix -> ix.accounts.map { Triple(it.publicKey.base58(), it.isSigner, it.isWritable) } }
    private fun programs(ixs: List<TransactionInstruction>) = ixs.map { it.programId.base58() }

    private val sample = listOf(
        revokeInstruction(key(2), me),
        approveInstruction(key(3), key(66), me, amount = 5uL),
        setAuthorityInstruction(key(3), me, AuthorityType.ACCOUNT_OWNER, key(66)),
    )

    @Test
    fun legacyRoundTripFromCompile() {
        val read = TransactionReader.read(LegacyTransaction.compile(me, key(9), sample))
        assertEquals("legacy", read.version)
        assertEquals(me.base58(), read.feePayer.base58())
        assertFalse(read.usesLookupTables)
        assertEquals(data(sample), data(read.instructions))
        assertEquals(programs(sample), programs(read.instructions))
        assertEquals(sample.map { ix -> ix.accounts.map { it.publicKey.base58() } }, read.instructions.map { ix -> ix.accounts.map { it.publicKey.base58() } })
    }

    @Test
    fun signerAndWritableFlagsComeFromTheHeader() {
        val read = TransactionReader.read(LegacyTransaction.compile(me, key(9), sample))
        val revoke = read.instructions.first()
        // revoke(source, owner): source writable, owner signer
        assertEquals(Triple(key(2).base58(), false, true), Triple(revoke.accounts[0].publicKey.base58(), revoke.accounts[0].isSigner, revoke.accounts[0].isWritable))
        assertTrue(revoke.accounts[1].isSigner)
    }

    @Test
    fun messageAloneIsAccepted() {
        val full = LegacyTransaction.compile(me, key(9), sample)
        val message = full.copyOfRange(1 + 64, full.size)
        val read = TransactionReader.readMessage(message)
        assertEquals("legacy", read.version)
        assertEquals(accounts(TransactionReader.read(full).instructions), accounts(read.instructions))
    }

    @Test
    fun guardSeesTheSameAlertsAfterReading() {
        val read = TransactionReader.read(LegacyTransaction.compile(me, key(9), sample))
        assertEquals(TransactionGuard.check(sample, me), TransactionGuard.check(read.instructions, me))
    }

    /** A v0 message: a SOL transfer from [me] to an account loaded from a lookup table. */
    private fun v0Message(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x80)
        out.write(byteArrayOf(1, 0, 1))
        out.write(2); out.write(me.bytes); out.write(system.bytes)
        out.write(ByteArray(32) { 9 })
        out.write(1) // one instruction
        out.write(1) // program: system
        out.write(2); out.write(0); out.write(2) // accounts: me, first loaded writable
        val transfer = byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (1_000_000L shr (8 * it)).toByte() }
        out.write(transfer.size); out.write(transfer)
        out.write(1) // one lookup table
        out.write(key(50).bytes)
        out.write(1); out.write(5) // writable indexes
        out.write(0) // readonly indexes
        return out.toByteArray()
    }

    @Test
    fun v0WithLookupTableMarksUnresolvedAccounts() {
        val whole = TransactionReader.read(byteArrayOf(1) + ByteArray(64) + v0Message())
        for (read in listOf(TransactionReader.readMessage(v0Message()), whole)) {
            assertEquals("v0", read.version)
            assertTrue(read.usesLookupTables)
            assertEquals(me.base58(), read.feePayer.base58())
            val ix = read.instructions.single()
            assertEquals(system.base58(), ix.programId.base58())
            assertTrue(ix.accounts[0].isSigner && ix.accounts[0].isWritable)
            assertEquals(VaultMessage.FROM_LOOKUP_TABLE.base58(), ix.accounts[1].publicKey.base58())
            assertTrue(ix.accounts[1].isWritable)
            assertFalse(ix.accounts[1].isSigner)
        }
    }

    @Test
    fun garbageIsRejected() {
        assertFailsWith<IllegalArgumentException> { TransactionReader.read(byteArrayOf(1, 2, 3)) }
        assertFailsWith<IllegalArgumentException> { TransactionReader.read(ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(byteArrayOf(1, 2, 3)) }
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(ByteArray(0)) }
    }

    @Test
    fun trailingBytesAreRejected() {
        val bytes = LegacyTransaction.compile(me, key(9), listOf(revokeInstruction(key(2), me))) + byteArrayOf(0)
        assertFailsWith<IllegalArgumentException> { TransactionReader.read(bytes) }
    }

    @Test
    fun unknownVersionIsRejected() {
        val message = v0Message().also { it[0] = 0x82.toByte() }
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(message) }
    }

    @Test
    fun accountIndexOutOfRangeIsRejected() {
        val message = v0Message()
        message[message.size - 1 - 1 - 1 - 32 - 1 - 12 - 1 - 1] = 7 // second account index of the instruction → past every key
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(message) }
    }

    /**
     * A v1 message (SIMD-0385): a SOL transfer from [me] to key(5), with a priority fee of 5000 lamports and a
     * compute-unit limit, then [extra] bytes. Signatures, when present, come after the message.
     */
    private fun v1Message(
        keys: List<SolanaPublicKey> = listOf(me, key(5), system),
        mask: Int = 0b111,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun le(value: Long, bytes: Int) = repeat(bytes) { out.write((value shr (8 * it)).toInt() and 0xFF) }
        out.write(0x81)
        out.write(byteArrayOf(1, 0, 1)) // one signer, system program read-only
        le(mask.toLong(), 4)
        out.write(ByteArray(32) { 9 }) // lifetime
        out.write(1) // one instruction
        out.write(keys.size)
        keys.forEach { out.write(it.bytes) }
        if (mask and 0b11 == 0b11) le(5000, 8)
        for (bit in 2..31) if (mask ushr bit and 1 != 0) le(200_000, 4)
        val transfer = byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (1_000_000L shr (8 * it)).toByte() }
        out.write(2) // program index: system
        out.write(2) // two accounts
        le(transfer.size.toLong(), 2)
        out.write(0); out.write(1)
        out.write(transfer)
        return out.toByteArray()
    }

    @Test
    fun v1MessageAloneOrWithItsSignatures() {
        for (read in listOf(TransactionReader.readMessage(v1Message()), TransactionReader.read(v1Message() + ByteArray(64)))) {
            assertEquals("v1", read.version)
            assertFalse(read.usesLookupTables)
            assertEquals(me.base58(), read.feePayer.base58())
            assertEquals(5000uL, read.priorityFeeLamports)
            val ix = read.instructions.single()
            assertEquals(system.base58(), ix.programId.base58())
            assertEquals(listOf(Triple(me.base58(), true, true), Triple(key(5).base58(), false, true)), accounts(read.instructions).single())
            assertEquals(2, ix.data[0].toInt())
        }
    }

    @Test
    fun v1TransferIsSeenByTheGuard() {
        val alerts = TransactionGuard.check(TransactionReader.readMessage(v1Message()).instructions, me)
        assertTrue(alerts.isNotEmpty())
    }

    @Test
    fun v1WithoutPriorityFeeHasNone() {
        assertEquals(null, TransactionReader.readMessage(v1Message(mask = 0b100)).priorityFeeLamports)
    }

    @Test
    fun v1SettingsThatAreNotKnownAreRefused() {
        for (known in listOf(0, 0b11, 0b100, 0b1000, 0b10000, 0b11111)) {
            assertEquals(1, TransactionReader.readMessage(v1Message(mask = known)).instructions.size)
        }
        for (bit in 5..31) {
            val bytes = v1Message(mask = 0b111 or (1 shl bit))
            assertFailsWith<IllegalArgumentException>("bit $bit") { TransactionReader.readMessage(bytes) }
            assertEquals(listOf("tx.unreadable"), TransactionExplainer.explainMessage(bytes, me).lines.map { it.action })
        }
    }

    @Test
    fun v1BrokenRulesAreRejected() {
        // Signatures must be all there in a transaction, absent from a message.
        assertFailsWith<IllegalArgumentException> { TransactionReader.read(v1Message() + ByteArray(10)) }
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(v1Message() + ByteArray(10)) }
        // Duplicate addresses are invalid in v1.
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(v1Message(keys = listOf(me, me, system))) }
        // The priority fee takes both of its bits or none.
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(v1Message(mask = 0b001)) }
        // Cut short.
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(v1Message().copyOfRange(0, 60)) }
    }

    // ---------- bytes that can be read two ways (R29) ----------

    private val memo = SolanaPublicKey.from("MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr")
    private val transfer5Sol = byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (5_000_000_000L shr (8 * it)).toByte() }

    /** The instruction count (one), the instruction, and data filling the message up to [total] bytes. */
    private fun lastInstruction(before: ByteArray, program: Int, accounts: List<Int>, data: ByteArray, total: Int, after: Int = 0): ByteArray {
        val head = before + byteArrayOf(1, program.toByte(), accounts.size.toByte()) + accounts.map { it.toByte() }.toByteArray()
        val length = total - head.size - 2 - after
        require(length in 128..16383 && data.size <= length)
        return head + byteArrayOf((length or 0x80).toByte(), (length shr 7).toByte()) + data + ByteArray(length - data.size + after)
    }

    /**
     * A legacy message with [count] signers and one instruction of [program], which also reads as a transaction with
     * [count] signature slots: the bytes after them are a second message, needing [required] signatures, with one
     * instruction of [hidden]. That second message only overwrites dummy keys of the first one. [trailing] bytes are
     * added that the first message counts as its data and the second does not.
     */
    private fun twoWays(
        program: SolanaPublicKey, data: ByteArray, hidden: SolanaPublicKey, hiddenData: ByteArray,
        count: Int = 1, required: Int = count, hiddenV0: Boolean = false, trailing: Int = 0,
    ): ByteArray {
        val total = 900
        val keys = listOf(me) + List(11) { key(it + 2) } + program
        val outer = lastInstruction(
            byteArrayOf(count.toByte(), 0, 1, keys.size.toByte()) + keys.fold(ByteArray(0)) { a, k -> a + k.bytes } + key(9).bytes,
            keys.lastIndex, listOf(0, 1), data, total + trailing,
        )
        val hiddenKeys = List(required) { if (it == 0) me else key(100 + it) } + key(5) + hidden
        val prefix = if (hiddenV0) byteArrayOf(-128) else byteArrayOf()
        val start = 1 + 64 * count
        val inner = lastInstruction(
            prefix + byteArrayOf(required.toByte(), 0, 1, hiddenKeys.size.toByte()) +
                hiddenKeys.fold(ByteArray(0)) { a, k -> a + k.bytes } + key(8).bytes,
            hiddenKeys.lastIndex, listOf(0, required), hiddenData, total - start,
            after = if (hiddenV0) 1 else 0, // no lookup table
        )
        // Only the head of the second message is written: the rest of the bytes is its data, whatever it holds.
        inner.copyInto(outer, start, 0, dataStart(prefix.size, hiddenKeys.size) + hiddenData.size)
        return outer
    }

    /** Where the data of a message built by [lastInstruction] with two accounts starts. */
    private fun dataStart(prefix: Int, keys: Int) = prefix + 4 + 32 * (keys + 1) + 7

    private fun assertUnreadable(explanation: Explanation) {
        val line = explanation.lines.single()
        assertEquals("tx.unreadable", line.action)
        assertEquals(Level.WARNING, line.level)
    }

    /** Refused by both functions, because each form is strictly valid. */
    private fun assertRefused(bytes: ByteArray) {
        for (read in listOf(TransactionReader::read, TransactionReader::readMessage)) {
            assertEquals("ambiguous bytes", assertFailsWith<IllegalArgumentException> { read(bytes, emptyMap()) }.message)
        }
        assertUnreadable(TransactionExplainer.explain(bytes, me))
        assertUnreadable(TransactionExplainer.explainMessage(bytes, me))
    }

    /** Both readings are valid: breaking the first byte of one leaves the other. */
    private fun assertBothValid(bytes: ByteArray, program: SolanaPublicKey, hidden: SolanaPublicKey, count: Int = 1) {
        val inner = bytes.copyOfRange(1 + 64 * count, bytes.size)
        assertEquals(hidden.base58(), TransactionReader.readMessage(inner).instructions.single().programId.base58())
        val outer = bytes.copyOf().also { it[1 + 64 * count] = 0x7F }
        assertEquals(program.base58(), TransactionReader.readMessage(outer).instructions.single().programId.base58())
    }

    @Test
    fun aTransferMessageThatAlsoReadsAsAMemoTransactionIsRefused() {
        val bytes = twoWays(system, transfer5Sol, hidden = memo, hiddenData = byteArrayOf())
        assertBothValid(bytes, system, memo)
        assertRefused(bytes)
    }

    @Test
    fun aMemoMessageThatAlsoReadsAsATransferTransactionIsRefused() {
        val bytes = twoWays(memo, "rent".encodeToByteArray(), hidden = system, hiddenData = transfer5Sol)
        assertBothValid(bytes, memo, system)
        assertRefused(bytes)
    }

    @Test
    fun aMessageThatAlsoReadsAsAV0OrTwoSignatureTransactionIsRefused() {
        for ((count, v0) in listOf(1 to true, 2 to false, 2 to true)) {
            val bytes = twoWays(system, transfer5Sol, hidden = memo, hiddenData = byteArrayOf(), count = count, hiddenV0 = v0)
            assertBothValid(bytes, system, memo, count)
            assertRefused(bytes)
        }
    }

    // ---------- the caller says which form it has (R30) ----------

    /**
     * A transfer of 5 SOL in the form of a transaction, with a memo "message" hidden over it. Wallet libraries
     * accept trailing bytes and a wrong signature count: the transfer is refused here, and the memo is never shown
     * in its place to who asks about a transaction.
     */
    @Test
    fun aTransactionThatDoesNotStrictlyReadIsNeverReadAsTheMessageHiddenInIt() {
        fun attack(count: Int = 1, required: Int = count, v0: Boolean = false, trailing: Int = 0) = twoWays(
            memo, "rent".encodeToByteArray(), hidden = system, hiddenData = transfer5Sol,
            count = count, required = required, hiddenV0 = v0, trailing = trailing,
        )
        val rows = listOf(attack(), attack(trailing = 1), attack(v0 = true, trailing = 1), attack(count = 2, required = 1))
        for (bytes in rows) assertUnreadable(TransactionExplainer.explain(bytes, me))
        // As a message they are the memo, and the network would take them as that: only the first is valid both ways.
        for (bytes in rows.drop(1)) {
            assertEquals("memo", TransactionExplainer.explainMessage(bytes, me).lines.single().action)
        }
        assertUnreadable(TransactionExplainer.explainMessage(rows.first(), me))
    }

    /** [transaction] and its message, each with the function for its form, and refused by the other one. */
    private fun assertSameLines(transaction: ByteArray, message: ByteArray) {
        assertEquals(
            accounts(TransactionReader.read(transaction).instructions),
            accounts(TransactionReader.readMessage(message).instructions),
        )
        val lines = TransactionExplainer.explain(transaction, me).lines
        assertTrue(lines.none { it.action == "tx.unreadable" }, lines.toString())
        assertEquals(lines, TransactionExplainer.explainMessage(message, me).lines)
        assertUnreadable(TransactionExplainer.explain(message, me))
        assertUnreadable(TransactionExplainer.explainMessage(transaction, me))
    }

    @Test
    fun aTransactionAndItsMessageGiveTheSameLines() {
        val compiled = LegacyTransaction.compile(me, key(9), sample)
        val signedLegacy = compiled.copyOf().also { for (i in 1..64) it[i] = i.toByte() }
        val signedV0 = byteArrayOf(1) + ByteArray(64) { (it + 1).toByte() } + v0Message()
        for (bytes in listOf(compiled, signedLegacy, signedV0, mainnet("pumpfun_v0.b64"))) {
            val signatures = bytes[0].toInt()
            val unsigned = bytes.copyOf().also { it.fill(0, 1, 1 + 64 * signatures) }
            val message = bytes.copyOfRange(1 + 64 * signatures, bytes.size)
            assertSameLines(bytes, message)
            assertSameLines(unsigned, message)
        }
        assertSameLines(v1Message() + ByteArray(64), v1Message())
        val v1 = mainnet("pumpfun_v1.b64")
        val signatures = 64 * TransactionReader.read(v1).signers.size
        assertSameLines(v1, v1.copyOfRange(0, v1.size - signatures))
        assertSameLines(v1.copyOf().also { it.fill(0, v1.size - signatures, v1.size) }, v1.copyOfRange(0, v1.size - signatures))
    }

    private fun mainnet(name: String) =
        java.util.Base64.getDecoder().decode(javaClass.getResource("/mainnet/$name")!!.readText().trim())

    /** Real pump.fun trades from mainnet, one per format, with the people taken out by tools/anonymize.mjs. */
    @Test
    fun realMainnetTransactionsAreRead() {
        val v1 = TransactionReader.read(mainnet("pumpfun_v1.b64"))
        assertEquals("v1", v1.version)
        assertEquals("HmptZLx19SZJAPq6kxSf1A8VKhQbaF8Qzmrw5JcyQtto", v1.feePayer.base58())
        assertEquals(13, v1.instructions.size)
        assertEquals(1_000_000uL, v1.priorityFeeLamports)
        assertTrue(v1.instructions.any { it.programId.base58() == "6EF8rrecthR5Dkzon8Nwu78hRvfCKubJ14M5uBEwF6P" })

        val v0 = TransactionReader.read(mainnet("pumpfun_v0.b64"))
        assertEquals("v0", v0.version)
        assertEquals("3xCnbKVjvaYagjRjxb3y7afxtQi9PJnJaivU5B9WmRRk", v0.feePayer.base58())
    }
}
