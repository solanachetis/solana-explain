package io.github.solanachetis.explain.read

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.squads.VaultMessage
import io.github.solanachetis.explain.u64
import java.nio.ByteBuffer

/** The accounts a v0 transaction takes from one address lookup table: the [table] and positions in its list. */
public data class LookupRef(
    public val table: SolanaPublicKey,
    public val writable: List<Int>,
    public val readonly: List<Int>,
)

/**
 * A transaction read back from its bytes. [usesLookupTables]: some accounts come from address lookup tables whose
 * content was not given, is too short or cannot be right, so they appear as [VaultMessage.FROM_LOOKUP_TABLE].
 * [signers]: every account whose signature the transaction needs, the [feePayer] first. Some may be named by no
 * instruction. [lookups]: the tables a v0 transaction names (none for legacy and v1).
 * [priorityFeeLamports]: the total priority fee a v1 transaction declares in its header (null when absent or
 * for legacy and v0, where the fee comes from ComputeBudget instructions).
 */
public data class ReadTransaction(
    public val version: String,
    public val feePayer: SolanaPublicKey,
    public val instructions: List<TransactionInstruction>,
    public val usesLookupTables: Boolean,
    public val signers: List<SolanaPublicKey>,
    public val lookups: List<LookupRef>,
    public val priorityFeeLamports: ULong? = null,
)

/**
 * Reads a Solana transaction, legacy, v0 or v1, from its bytes: [read] for a whole transaction, [readMessage] for its
 * message alone. The caller says which one it holds; the reader never tries one form in place of the other.
 */
public object TransactionReader {
    private const val V1 = 0x81

    // The network's limits, "Transaction Constraints" (the "prior max" column is that of legacy and v0):
    // https://github.com/solana-foundation/solana-improvement-documents/blob/main/proposals/0385-transaction-v1.md
    // Sizes are those of the whole transaction, signatures included.
    private const val MAX_SIZE = 1232
    private const val MAX_V1_SIZE = 4096
    private const val MAX_V1_SIGNATURES = 12
    private const val MAX_V1_ACCOUNTS = 64
    private const val MAX_V1_INSTRUCTIONS = 64
    private const val SIGNATURE_SIZE = 64

    // The settings a v1 header can hold, by their bit in its config mask: the priority fee (two bits, for 8 bytes), the
    // compute unit limit, the loaded data size limit and the heap size (4 bytes each). With any other bit, what follows
    // cannot be placed with certainty. As in @solana/kit 8.7.0:
    // https://github.com/anza-xyz/kit/blob/v8.7.0/packages/transaction-messages/src/v1-transaction-config.ts
    private const val V1_SETTINGS = 0b11111

    /**
     * Reads a whole transaction: what you hand to signTransactions or signAndSendTransactions, with its signature
     * slots, filled or empty. Legacy and v0 put them first, v1 (SIMD-0385) puts them after the message. Anything else
     * throws [IllegalArgumentException], a message alone included: use [readMessage] for that. So do bytes that would
     * also read as a message alone, and a transaction larger than the network accepts.
     *
     * [tables] is the content of address lookup tables, by table address in base58. An account whose table is missing
     * or too short stays [VaultMessage.FROM_LOOKUP_TABLE], and so does a loaded address that repeats another account
     * of the transaction. Nothing else about the content can be checked here: it is trusted as given. A wrong table
     * can change names, amounts and which account is taken for a vault, so it must come from the table accounts on
     * chain, through an RPC server the app trusts.
     */
    public fun read(transaction: ByteArray, tables: Map<String, List<SolanaPublicKey>> = emptyMap()): ReadTransaction =
        onlyReading(transaction, tables, ::parseTransaction, ::parseMessage)

    /**
     * Reads message bytes, without any signature slot: only for when you hold the message itself. For what you hand to
     * signTransactions or signAndSendTransactions, use [read]. Anything else throws [IllegalArgumentException], as do
     * bytes that would also read as a whole transaction, and a message whose signed transaction would be larger than
     * the network accepts. [tables] is as for [read].
     */
    public fun readMessage(message: ByteArray, tables: Map<String, List<SolanaPublicKey>> = emptyMap()): ReadTransaction =
        onlyReading(message, tables, ::parseMessage, ::parseTransaction)

    /**
     * [bytes] read in the form the caller named. A safety net for a caller who names the wrong one: bytes that are
     * also strictly valid in the [other] form are refused. It is decided on the bytes alone, not on the [tables].
     */
    private fun onlyReading(
        bytes: ByteArray,
        tables: Map<String, List<SolanaPublicKey>>,
        parse: (ByteArray, Map<String, List<SolanaPublicKey>>) -> ReadTransaction,
        other: (ByteArray, Map<String, List<SolanaPublicKey>>) -> ReadTransaction,
    ): ReadTransaction {
        require(bytes.isNotEmpty()) { "empty transaction" }
        val read = parse(bytes, tables)
        require(runCatching { other(bytes, tables) }.isFailure) { "ambiguous bytes" }
        return read
    }

    private fun parseTransaction(bytes: ByteArray, tables: Map<String, List<SolanaPublicKey>>): ReadTransaction {
        val c = Cursor(bytes)
        // For the network no signature count starts like v1: 0x81 would need a second byte, and be 128 or more (or a
        // two-byte spelling of 1, which it refuses). A wallet library without v1 may still read such a count, and look
        // for the message after 128 signatures or more: MAX_V1_SIZE leaves no room for them, which makes this safe.
        if (bytes[0].toInt() and 0xFF == V1) return readV1(c, signed = true)
        require(bytes.size <= MAX_SIZE) { "transaction too large" }
        val signatures = c.shortVec()
        require(signatures in 1..127) { "bad signature count" }
        c.skip(SIGNATURE_SIZE * signatures)
        val read = readMessageBody(c, tables)
        require(read.signers.size == signatures) { "signature count does not match the message" }
        return read
    }

    private fun parseMessage(bytes: ByteArray, tables: Map<String, List<SolanaPublicKey>>): ReadTransaction {
        val c = Cursor(bytes)
        if (bytes[0].toInt() and 0xFF == V1) return readV1(c, signed = false)
        require(bytes.size <= MAX_SIZE) { "transaction too large" }
        val read = readMessageBody(c, tables)
        // With the signature count, one byte at this size, and the signatures.
        require(bytes.size + 1 + SIGNATURE_SIZE * read.signers.size <= MAX_SIZE) { "transaction too large" }
        return read
    }

    /** Consumes every byte or throws. */
    private fun readMessageBody(c: Cursor, tables: Map<String, List<SolanaPublicKey>>): ReadTransaction {
        val first = c.u8()
        val version: String
        val numRequired: Int
        if (first and 0x80 != 0) {
            require(first and 0x7F == 0) { "unsupported version ${first and 0x7F}" }
            version = "v0"
            numRequired = c.u8()
        } else {
            version = "legacy"
            numRequired = first
        }
        val readonlySigned = c.u8()
        val readonlyUnsigned = c.u8()
        val keys = List(c.count(32)) { SolanaPublicKey(c.take(32)) }
        require(keys.isNotEmpty() && numRequired in 1..keys.size) { "bad message header" }
        require(readonlySigned <= numRequired && readonlyUnsigned <= keys.size - numRequired) { "bad message header" }
        c.skip(32) // recent blockhash

        val raws = List(c.count(3)) { // program, account count, data length
            val program = c.u8()
            val accounts = List(c.count(1)) { c.u8() }
            Raw(program, accounts, c.take(c.shortVec()))
        }

        fun indexes() = List(c.count(1)) { c.u8() }
        val lookups = if (version == "v0") {
            List(c.count(34)) { LookupRef(SolanaPublicKey(c.take(32)), indexes(), indexes()) }
        } else {
            emptyList()
        }
        require(c.atEnd()) { "extra bytes after the message" }

        // As on chain: the writable addresses of every table in order, then the readonly ones.
        fun load(wanted: (LookupRef) -> List<Int>) = lookups.flatMap { ref ->
            val table = tables[ref.table.base58()]
            wanted(ref).map { table?.getOrNull(it) ?: VaultMessage.FROM_LOOKUP_TABLE }
        }
        val named = load { it.writable }
        val namedReadonly = load { it.readonly }
        // An address named twice makes the runtime refuse the transaction, so the table content given for it is wrong:
        // https://github.com/anza-xyz/agave/blob/v3.0.0/accounts-db/src/account_locks.rs (validate_account_locks)
        val times = (keys + named + namedReadonly).groupingBy { ByteBuffer.wrap(it.bytes) }.eachCount()
        fun once(loaded: List<SolanaPublicKey>) =
            loaded.map { if (times[ByteBuffer.wrap(it.bytes)] == 1) it else VaultMessage.FROM_LOOKUP_TABLE }
        val writable = once(named)
        val readonly = once(namedReadonly)
        val unresolved = (writable + readonly).any { it.bytes.contentEquals(VaultMessage.FROM_LOOKUP_TABLE.bytes) }

        val instructions = instructions(keys, numRequired, readonlySigned, readonlyUnsigned, raws, writable, readonly)
        return ReadTransaction(version, keys.first(), instructions, unresolved, keys.take(numRequired), lookups)
    }

    /**
     * v1 (SIMD-0385): version, header, config mask, lifetime, counts, addresses, config values, instruction headers,
     * instruction payloads, then the signatures: all of them in a transaction ([signed]), none in a message.
     */
    private fun readV1(c: Cursor, signed: Boolean): ReadTransaction {
        require(c.u8() == V1)
        val numRequired = c.u8()
        require(numRequired <= MAX_V1_SIGNATURES) { "too many signatures" }
        val signatureBytes = SIGNATURE_SIZE * numRequired
        require(c.size + (if (signed) 0 else signatureBytes) <= MAX_V1_SIZE) { "transaction too large" }
        val readonlySigned = c.u8()
        val readonlyUnsigned = c.u8()
        val mask = c.u32()
        c.skip(32) // lifetime (recent blockhash)
        val numInstructions = c.u8()
        require(numInstructions <= MAX_V1_INSTRUCTIONS) { "too many instructions" }
        val numKeys = c.u8()
        require(numKeys <= MAX_V1_ACCOUNTS) { "too many accounts" }
        val keys = List(numKeys) { SolanaPublicKey(c.take(32)) }
        require(numRequired >= 1 && readonlySigned < numRequired) { "bad message header" }
        require(keys.size >= numRequired + readonlyUnsigned) { "bad message header" }
        require(keys.map { it.base58() }.toSet().size == keys.size) { "duplicate address" }
        require(mask and V1_SETTINGS.inv() == 0) { "unknown setting" }
        require(mask and 0b11 == 0 || mask and 0b11 == 0b11) { "priority fee needs both of its bits" }
        val values = c.take(4 * Integer.bitCount(mask))
        val priorityFee = if (mask and 0b11 == 0b11) {
            u64(values, 0)
        } else {
            null
        }
        val headers = List(numInstructions) { Triple(c.u8(), c.u8(), c.u16()) }
        val raws = headers.map { (program, accounts, data) -> Raw(program, List(accounts) { c.u8() }, c.take(data)) }
        require(c.remaining() == if (signed) signatureBytes else 0) { "signatures do not match the message" }
        val instructions = instructions(keys, numRequired, readonlySigned, readonlyUnsigned, raws, emptyList(), emptyList())
        return ReadTransaction(
            "v1", keys.first(), instructions, usesLookupTables = false, signers = keys.take(numRequired),
            lookups = emptyList(), priorityFeeLamports = priorityFee,
        )
    }

    private class Raw(val program: Int, val accounts: List<Int>, val data: ByteArray)

    private fun instructions(
        keys: List<SolanaPublicKey>,
        numRequired: Int,
        readonlySigned: Int,
        readonlyUnsigned: Int,
        raws: List<Raw>,
        loadedWritable: List<SolanaPublicKey>,
        loadedReadonly: List<SolanaPublicKey>,
    ): List<TransactionInstruction> {
        fun writable(i: Int) = if (i < numRequired) i < numRequired - readonlySigned else i < keys.size - readonlyUnsigned
        fun account(i: Int) = when {
            i < keys.size -> AccountMeta(keys[i], i < numRequired, writable(i))
            i < keys.size + loadedWritable.size -> AccountMeta(loadedWritable[i - keys.size], false, true)
            i < keys.size + loadedWritable.size + loadedReadonly.size ->
                AccountMeta(loadedReadonly[i - keys.size - loadedWritable.size], false, false)
            else -> throw IllegalArgumentException("account index $i out of range")
        }
        return raws.map { raw ->
            // A program never comes from a lookup table: the runtime refuses it.
            require(raw.program < keys.size) { "program index ${raw.program} out of range" }
            TransactionInstruction(keys[raw.program], raw.accounts.map(::account), raw.data)
        }
    }

    private class Cursor(private val bytes: ByteArray) {
        private var o = 0
        val size get() = bytes.size
        fun atEnd() = o == bytes.size
        fun remaining() = bytes.size - o
        fun u8(): Int {
            require(o < bytes.size) { "unexpected end of transaction" }
            return bytes[o++].toInt() and 0xFF
        }
        fun take(n: Int): ByteArray {
            require(n >= 0 && o + n <= bytes.size) { "unexpected end of transaction" }
            return bytes.copyOfRange(o, o + n).also { o += n }
        }
        fun skip(n: Int) { take(n) }
        /** Little-endian, as SIMD-0385 encodes its fixed-width fields. */
        fun u16() = u8() or (u8() shl 8)
        fun u32() = u16() or (u16() shl 16)
        /** A [shortVec] number of items of at least [itemSize] bytes each, refused if they cannot all be there. */
        fun count(itemSize: Int) = shortVec().also { require(it <= remaining() / itemSize) { "unexpected end of transaction" } }
        /** Compact-u16, as Solana encodes lengths: 7 bits per byte, at most 3 bytes. */
        fun shortVec(): Int {
            var value = 0
            for (shift in 0..14 step 7) {
                val b = u8()
                value = value or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) return value
            }
            throw IllegalArgumentException("length too long")
        }
    }
}
