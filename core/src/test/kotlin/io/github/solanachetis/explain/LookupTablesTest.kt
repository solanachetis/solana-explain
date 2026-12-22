package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.read.LookupRef
import io.github.solanachetis.explain.read.ReadTransaction
import io.github.solanachetis.explain.read.TransactionReader
import io.github.solanachetis.explain.squads.VaultMessage
import java.io.ByteArrayOutputStream
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Reading a v0 transaction with, and without, the content of the address lookup tables it names. */
class LookupTablesTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private fun fake(table: Int, i: Int) = SolanaPublicKey(ByteArray(32) { if (it == 0) table.toByte() else if (it == 1) i.toByte() else 99 })
    private val me = key(1)
    private val tableA = key(50)
    private val tableB = key(51)
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val placeholder = VaultMessage.FROM_LOOKUP_TABLE.base58()

    private val pumpfun = Base64.decode(javaClass.getResource("/mainnet/pumpfun_v0.b64")!!.readText().trim())

    private fun metas(read: ReadTransaction) = read.instructions.flatMap { it.accounts }
    private fun addresses(read: ReadTransaction) = metas(read).map { it.publicKey.base58() }

    /** Tables just long enough for every index [refs] uses, with a different address in every slot. */
    private fun tablesFor(refs: List<LookupRef>) = refs.mapIndexed { t, ref ->
        ref.table.base58() to List((ref.writable + ref.readonly).max() + 1) { fake(t, it) }
    }.toMap()

    /**
     * A v0 message with one signer [me], the static [keys] after it, one instruction and the tables [refs].
     * [accounts] and [program] are account indexes: static first, then loaded writable, then loaded readonly.
     */
    private fun v0(
        keys: List<SolanaPublicKey>, program: Int, accounts: List<Int>, data: ByteArray, refs: List<LookupRef>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(-128, 1, 0, 0))
        out.write(keys.size + 1)
        (listOf(me) + keys).forEach { out.write(it.bytes) }
        out.write(ByteArray(32) { 9 })
        out.write(1)
        out.write(program)
        out.write(accounts.size)
        accounts.forEach { out.write(it) }
        // Compact-u16, enough for the sizes used here.
        if (data.size < 128) out.write(data.size) else out.write(byteArrayOf((data.size or 0x80).toByte(), (data.size shr 7).toByte()))
        out.write(data)
        out.write(refs.size)
        for (ref in refs) {
            out.write(ref.table.bytes)
            for (indexes in listOf(ref.writable, ref.readonly)) {
                out.write(indexes.size)
                indexes.forEach { out.write(it) }
            }
        }
        return out.toByteArray()
    }

    private val transfer = byteArrayOf(2, 0, 0, 0) + ByteArray(8) { (1_000_000L shr (8 * it)).toByte() }

    /** A SOL transfer from [me] to the address at [index] of the table. */
    private fun sendToTable(index: Int) = v0(listOf(system), 1, listOf(0, 2), transfer, listOf(LookupRef(tableA, listOf(index), emptyList())))

    @Test
    fun `lists the lookup tables`() {
        val lookups = TransactionReader.read(pumpfun).lookups
        assertTrue(lookups.isNotEmpty())
        // The message ends with this section: writing it back must give the same bytes.
        val section = ByteArrayOutputStream()
        section.write(lookups.size)
        for (ref in lookups) {
            section.write(ref.table.bytes)
            for (indexes in listOf(ref.writable, ref.readonly)) {
                section.write(indexes.size)
                indexes.forEach { section.write(it) }
            }
        }
        assertContentEquals(section.toByteArray(), pumpfun.copyOfRange(pumpfun.size - section.size(), pumpfun.size))
    }

    @Test
    fun `legacy and v1 have no lookup tables`() {
        val v1 = Base64.decode(javaClass.getResource("/mainnet/pumpfun_v1.b64")!!.readText().trim())
        val legacy = LegacyTransaction.compile(me, key(9), listOf(TransactionInstruction(system, emptyList(), transfer)))
        for (bytes in listOf(v1, legacy)) assertEquals(emptyList(), TransactionReader.read(bytes).lookups)
    }

    @Test
    fun `resolves with the tables`() {
        val without = TransactionReader.read(pumpfun)
        assertTrue(without.usesLookupTables)
        assertTrue(placeholder in addresses(without))
        val tables = tablesFor(without.lookups)
        val read = TransactionReader.read(pumpfun, tables)
        assertFalse(read.usesLookupTables)
        assertFalse(placeholder in addresses(read))
        val loadedWritable = without.lookups.flatMap { ref -> ref.writable.map { tables.getValue(ref.table.base58())[it].base58() } }
        val loadedReadonly = without.lookups.flatMap { ref -> ref.readonly.map { tables.getValue(ref.table.base58())[it].base58() } }
        for ((before, after) in metas(without).zip(metas(read))) {
            if (before.publicKey.base58() == placeholder) {
                assertTrue(after.publicKey.base58() in if (after.isWritable) loadedWritable else loadedReadonly)
            } else {
                assertEquals(before.publicKey.base58(), after.publicKey.base58())
            }
            assertEquals(before.isSigner to before.isWritable, after.isSigner to after.isWritable)
        }
    }

    @Test
    fun `loaded addresses are the writable ones of every table, then the readonly ones`() {
        val refs = listOf(LookupRef(tableA, listOf(1), listOf(0)), LookupRef(tableB, listOf(2, 0), listOf(1)))
        val bytes = v0(listOf(system), 1, listOf(2, 3, 4, 5, 6), byteArrayOf(), refs)
        val read = TransactionReader.readMessage(bytes, tablesFor(refs))
        assertEquals(listOf(fake(0, 1), fake(1, 2), fake(1, 0), fake(0, 0), fake(1, 1)).map { it.base58() }, addresses(read))
        assertEquals(listOf(true, true, true, false, false), metas(read).map { it.isWritable })
        assertTrue(metas(read).none { it.isSigner })
    }

    @Test
    fun `missing table or short table keeps placeholders`() {
        val refs = listOf(LookupRef(tableA, listOf(0, 3), listOf(1)), LookupRef(tableB, listOf(2), emptyList()))
        val bytes = v0(listOf(system), 1, listOf(2, 3, 4, 5), byteArrayOf(), refs)
        // Table A holds two addresses, so its index 3 is past the end; table B is not given.
        val read = TransactionReader.readMessage(bytes, mapOf(tableA.base58() to listOf(fake(0, 0), fake(0, 1))))
        assertEquals(listOf(fake(0, 0).base58(), placeholder, placeholder, fake(0, 1).base58()), addresses(read))
        assertTrue(read.usesLookupTables)
        for (tables in listOf(emptyMap(), mapOf(tableA.base58() to emptyList<SolanaPublicKey>()))) {
            val none = TransactionReader.readMessage(bytes, tables)
            assertEquals(List(4) { placeholder }, addresses(none))
            assertTrue(none.usesLookupTables)
        }
        val real = TransactionReader.read(pumpfun)
        val short = tablesFor(real.lookups).mapValues { it.value.dropLast(1) }
        assertTrue(TransactionReader.read(pumpfun, short).usesLookupTables)
    }

    @Test
    fun `a table that is too long or holds an unused address twice changes nothing`() {
        val bytes = sendToTable(1)
        val long = List(1000) { fake(0, 7) }
        val read = TransactionReader.readMessage(bytes, mapOf(tableA.base58() to long, tableB.base58() to long))
        assertFalse(read.usesLookupTables)
        assertEquals(listOf(me.base58(), fake(0, 7).base58()), addresses(read))
    }

    // R28: the runtime refuses a transaction naming an address twice, so such a table content is wrong or lying.
    @Test
    fun `a table naming my own address as the destination does not read as to me`() {
        val bytes = sendToTable(0)
        val read = TransactionReader.readMessage(bytes, mapOf(tableA.base58() to listOf(me)))
        assertTrue(read.usesLookupTables)
        assertEquals(listOf(me.base58(), placeholder), addresses(read))
        val line = TransactionExplainer.explain(read, me, GuardTexts.EN).lines.single()
        assertEquals(TransactionExplainer.explainMessage(bytes, me).lines.single(), line)
        assertFalse("${me.base58().take(4)}…" in line.text, line.text)
    }

    @Test
    fun `a loaded address that repeats a static mint or program is not taken`() {
        val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
        val refs = listOf(LookupRef(tableA, listOf(0), listOf(1, 2)))
        val bytes = v0(listOf(system, usdc), 1, listOf(2, 3, 4, 5), byteArrayOf(), refs)
        val read = TransactionReader.readMessage(bytes, mapOf(tableA.base58() to listOf(usdc, system, fake(0, 2))))
        // The static keys keep their address.
        assertEquals(listOf(usdc.base58(), placeholder, placeholder, fake(0, 2).base58()), addresses(read))
        assertEquals(system.base58(), read.instructions.single().programId.base58())
        assertTrue(read.usesLookupTables)
    }

    @Test
    fun `an address loaded twice is taken nowhere`() {
        val twice = fake(0, 0)
        val oneTable = listOf(LookupRef(tableA, listOf(0, 2), listOf(1)))
        val twoTables = listOf(LookupRef(tableA, listOf(0, 2), emptyList()), LookupRef(tableB, emptyList(), listOf(0)))
        val cases = listOf(
            oneTable to mapOf(tableA.base58() to listOf(twice, twice, fake(0, 2))),
            twoTables to mapOf(tableA.base58() to listOf(twice, fake(0, 1), fake(0, 2)), tableB.base58() to listOf(twice)),
            // The same position asked for twice.
            listOf(LookupRef(tableA, listOf(0, 2), listOf(0))) to mapOf(tableA.base58() to listOf(twice, fake(0, 1), fake(0, 2))),
        )
        for ((refs, tables) in cases) {
            val read = TransactionReader.readMessage(v0(listOf(system), 1, listOf(2, 3, 4), byteArrayOf(), refs), tables)
            assertEquals(listOf(placeholder, fake(0, 2).base58(), placeholder), addresses(read))
            assertTrue(read.usesLookupTables)
        }
    }

    @Test
    fun `a table index of 255 works`() {
        val table = List(256) { fake(0, it) }
        val read = TransactionReader.readMessage(sendToTable(255), mapOf(tableA.base58() to table))
        assertEquals(fake(0, 255).base58(), addresses(read).last())
        assertEquals(placeholder, addresses(TransactionReader.readMessage(sendToTable(255), mapOf(tableA.base58() to table.dropLast(1)))).last())
    }

    @Test
    fun `the signers come from the header`() {
        val signatures = pumpfun[0].toInt()
        val message = pumpfun.copyOfRange(1 + 64 * signatures, pumpfun.size)
        assertEquals(message[1].toInt(), TransactionReader.read(pumpfun).signers.size)
        assertEquals(message[1].toInt(), TransactionReader.readMessage(message).signers.size)

        val legacy = LegacyTransaction.compile(me, key(9), listOf(TransactionInstruction(system, listOf(AccountMeta(key(2), true, false)), transfer)))
        for (read in listOf(TransactionReader.read(legacy), TransactionReader.readMessage(legacy.copyOfRange(1 + 2 * 64, legacy.size)))) {
            assertEquals(listOf(me, key(2)).map { it.base58() }, read.signers.map { it.base58() })
        }

        val v1 = Base64.decode(javaClass.getResource("/mainnet/pumpfun_v1.b64")!!.readText().trim())
        assertEquals(v1[1].toInt(), TransactionReader.read(v1).signers.size)
    }

    @Test
    fun `a table resolves the multisig of a proposal`() {
        val multisig = key(4)
        val vault = vaultOf(multisig)
        val squads = SolanaPublicKey.from("SQDS4ep65T869zMMBKyuUq6aD6EgTu8psMjkvj52pCf")
        val approve = Token.Approve(key(2), key(66), vault, ULong.MAX_VALUE, emptyList()).toInstruction()
        val create = Squads.VaultTransactionCreate(
            multisig, key(41), me, me, system,
            VaultTransactionCreateArgs(0u, 0u, VaultMessage.compile(vault, listOf(approve)).encode(), null),
        ).toInstruction()
        // Static: me, the transaction account, the system program, Squads. Loaded: the multisig.
        val accounts = listOf(4, 1, 0, 0, 2)
        val bytes = v0(listOf(key(41), system, squads), 3, accounts, create.data, listOf(LookupRef(tableA, listOf(0), emptyList())))
        fun explain(tables: Map<String, List<SolanaPublicKey>>) =
            TransactionExplainer.explain(TransactionReader.readMessage(bytes, tables), me, GuardTexts.EN).lines

        assertEquals(listOf("squads.vault.notFound", "approve.unlimited"), explain(emptyMap()).map { it.action })
        val line = explain(mapOf(tableA.base58() to listOf(multisig))).single()
        assertEquals("approve.unlimited", line.action)
        assertEquals(Level.DANGER, line.level)
        assertTrue(line.inVault)
    }

    @Test
    fun `the program id never comes from a table`() {
        // The runtime refuses it (solana-sdk, message/src/versions/v0/mod.rs, sanitize): so does the reader.
        val bytes = v0(emptyList(), 1, listOf(0), transfer, listOf(LookupRef(tableA, listOf(0), emptyList())))
        val tables = mapOf(tableA.base58() to listOf(system))
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(bytes) }
        assertFailsWith<IllegalArgumentException> { TransactionReader.readMessage(bytes, tables) }
        val line = TransactionExplainer.explainMessage(bytes, me).lines.single()
        assertEquals("tx.unreadable", line.action)
        assertEquals(Level.WARNING, line.level)
        // An instruction that reaches the guard with a placeholder for a program is still said.
        val unnamed = TransactionInstruction(VaultMessage.FROM_LOOKUP_TABLE, emptyList(), transfer)
        val alert = TransactionGuard.check(listOf(unnamed), me).single()
        assertEquals(Level.UNCHECKED, alert.level)
        assertEquals("unknown.program", alert.action)
    }
}
