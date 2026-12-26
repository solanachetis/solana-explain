package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.SquadsMultisigProgramInstruction as Squads
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.generated.token.instructions.TokenInstruction as Token
import io.github.solanachetis.explain.generated.token.types.AuthorityType
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.Run
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.guard.isTokenBatch
import io.github.solanachetis.explain.guard.readBatch
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A proposal is read by everyone who may be a party to it, and nothing one of them sees is left out (R27). */
class EveryReadingTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val multisig = key(4)
    private val vault = vaultOf(multisig)
    private val x = key(66)
    private val e = key(77)
    private val fresh = key(88)
    private val tokA = key(2)
    private val tokB = key(3)
    private val none = emptyList<SolanaPublicKey>()
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val table = VaultMessage.FROM_LOOKUP_TABLE

    private class Ix(val program: SolanaPublicKey, val accounts: List<SolanaPublicKey>, val data: ByteArray)

    private fun ix(source: TransactionInstruction, vararg spare: SolanaPublicKey) =
        Ix(source.programId, source.accounts.map { it.publicKey } + spare, source.data)

    private fun batch(inner: List<Ix>, spares: List<SolanaPublicKey>) = Ix(
        token, inner.flatMap { it.accounts } + spares,
        inner.fold(byteArrayOf(-1)) { d, i -> d + byteArrayOf(i.accounts.size.toByte(), i.data.size.toByte()) + i.data },
    )

    /** [table] in an account list stands for an account loaded from a lookup table. */
    private fun message(signers: List<SolanaPublicKey>, ixs: List<Ix>): ByteArray {
        val keys = (signers + ixs.flatMap { it.accounts + it.program }.filter { it !== table }).distinctBy { it.base58() }
        fun index(k: SolanaPublicKey) = if (k === table) keys.size else keys.indexOfFirst { it.base58() == k.base58() }
        return byteArrayOf(signers.size.toByte(), signers.size.toByte(), 0, keys.size.toByte()) +
            keys.fold(ByteArray(0)) { a, k -> a + k.bytes } + byteArrayOf(ixs.size.toByte()) +
            ixs.fold(ByteArray(0)) { a, i ->
                a + byteArrayOf(index(i.program).toByte(), i.accounts.size.toByte()) +
                    i.accounts.map { index(it).toByte() }.toByteArray() +
                    byteArrayOf(i.data.size.toByte(), (i.data.size shr 8).toByte()) + i.data
            } + byteArrayOf(1) + key(50).bytes + byteArrayOf(0, 1, 0)
    }

    /** With [lost], the multisig address comes from the outer table, so the vault cannot be found. */
    private fun proposal(message: ByteArray, lost: Boolean) = Squads.VaultTransactionCreate(
        if (lost) table else multisig, key(41), key(5), key(5), system, VaultTransactionCreateArgs(0u, 0u, message, null),
    ).toInstruction()

    private fun check(signers: List<SolanaPublicKey>, vararg ixs: Ix, lost: Boolean = false) =
        TransactionGuard.check(listOf(proposal(message(signers, ixs.toList()), lost)), me)

    private fun send(owner: SolanaPublicKey, source: SolanaPublicKey = tokA) =
        Token.TransferChecked(source, usdc, x, owner, 5_000_000_000uL, 6u, none).toInstruction()
    private fun approve(owner: SolanaPublicKey) = Token.Approve(tokA, x, owner, ULong.MAX_VALUE, none).toInstruction()
    private fun init(account: SolanaPublicKey, owner: SolanaPublicKey) =
        Token.InitializeAccount3(account, usdc, owner).toInstruction()

    private fun le(v: ULong, size: Int = 8) = ByteArray(size) { (v shr (8 * it)).toByte() }
    private val sol5000 = 5_000_000_000_000uL

    private fun assertSaid(alerts: List<Alert>, action: String, inVault: Boolean? = null, text: String = "") {
        assertTrue(
            alerts.any { it.action == action && (inVault == null || it.inVault == inVault) && text in it.message },
            "no $action in $alerts",
        )
    }

    // ---------- every signer, when the vault is not found ----------

    @Test
    fun `an account set up in another signer's name is said whatever the order`() {
        for (signers in listOf(listOf(x, vault), listOf(vault, x))) {
            val alerts = check(signers, ix(init(fresh, x)), ix(send(vault, fresh)), lost = true)
            assertSaid(alerts, "account.init.other")
            assertSaid(alerts, "transfer.checked")
        }
    }

    @Test
    fun `my own reading is made even where I am not listed`() {
        assertSaid(check(listOf(me, e), ix(init(fresh, e)), lost = true), "account.init.other")
    }

    // ---------- my loss is told as mine ----------

    @Test
    fun `a loss through a table copy of me is told as mine`() {
        for (loss in listOf(send(table), approve(table))) {
            val inner = ix(loss)
            val action = if (loss.data[0].toInt() == 12) "transfer.checked" else "approve.unlimited"
            val alerts = check(listOf(vault, me), batch(listOf(inner), listOf(vault, me)))
            assertSaid(alerts, action, inVault = false, text = "your wallet: ")
            assertSaid(alerts, action, inVault = true, text = "the vault: ")
        }
    }

    @Test
    fun `my loss is told as mine when the vault or another signer is only listed`() {
        assertSaid(check(listOf(vault, me), ix(send(me), vault)), "transfer.checked", inVault = false)
        assertSaid(check(listOf(me, e), ix(send(me), e), lost = true), "transfer.checked", inVault = false)
    }

    @Test
    fun `what does not name me is not told as my wallet's doing`() {
        val alerts = check(listOf(me, e), ix(init(fresh, e)), lost = true)
        val line = alerts.single { it.action == "account.init.other" }
        assertTrue(line.message.startsWith("If this proposal is run: "), line.message)
        assertEquals(true, line.inVault)
        val french = TransactionGuard.check(listOf(proposal(message(listOf(me, e), listOf(ix(init(fresh, e)))), true)), me, GuardTexts.FR)
        assertContains(french.single { it.action == "account.init.other" }.message, "Si cette proposition est exécutée : ")
    }

    // ---------- what is paid is said ----------

    @Test
    fun `a payment stays said when a table copy could also be the funder's own account`() {
        // Prefunded create: new account, funder; lamports, space, owner.
        val create = Ix(system, listOf(table, vault, x), le(13uL, 4) + le(sol5000) + le(1uL) + system.bytes)
        val alerts = check(listOf(vault, x), create)
        assertSaid(alerts, "sys.createAccount", text = "5000 SOL")
        assertSaid(alerts, "sys.allocate")
    }

    @Test
    fun `an account handed to a program still says what is paid into it`() {
        val create = Ix(system, listOf(vault, table), le(0uL, 4) + le(sol5000) + le(1uL) + token.bytes)
        val prefunded = Ix(system, listOf(table, vault), le(13uL, 4) + le(sol5000) + le(1uL) + token.bytes)
        for (ix in listOf(create, prefunded)) {
            val alerts = check(listOf(vault), ix)
            assertSaid(alerts, "assign.mine")
            assertSaid(alerts, "sys.createAccount", text = "5000 SOL")
        }
    }

    @Test
    fun `a payment to a new account that is a table copy is said once`() {
        val create = Ix(system, listOf(vault, table), le(0uL, 4) + le(sol5000) + le(1uL) + token.bytes)
        val prefunded = Ix(system, listOf(table, vault), le(13uL, 4) + le(sol5000) + le(1uL) + token.bytes)
        val reserved = Ix(system, listOf(table, vault), le(13uL, 4) + le(sol5000) + le(1uL) + system.bytes)
        for (ix in listOf(create, prefunded, reserved)) {
            val alerts = check(listOf(vault), ix)
            assertEquals(1, alerts.count { it.action == "sys.createAccount" }, alerts.toString())
        }
    }

    @Test
    fun `my payment to a new account that is a table copy is said inside a proposal`() {
        for (owner in listOf(token, system)) {
            val create = Ix(system, listOf(me, table), le(0uL, 4) + le(sol5000) + le(1uL) + owner.bytes)
            val prefunded = Ix(system, listOf(table, me), le(13uL, 4) + le(sol5000) + le(1uL) + owner.bytes)
            for (ix in listOf(create, prefunded)) {
                val alerts = check(listOf(vault, me), ix)
                assertSaid(alerts, "sys.createAccount", inVault = false, text = "5000 SOL")
            }
        }
    }

    // ---------- nothing changes for an ordinary proposal ----------

    @Test
    fun `an ordinary proposal reads as before`() {
        val memo = Ix(SolanaPublicKey.from("MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr"), none, "rent".encodeToByteArray())
        val alerts = check(
            listOf(vault), ix(approve(vault)), batch(listOf(ix(send(vault)), ix(send(vault))), none), memo, ix(init(fresh, x)),
        )
        fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }
        val sent = "If approved, the vault: Sends 5000 USDC to ${short(x)}."
        assertEquals(
            listOf("approve.unlimited", "transfer.checked", "transfer.checked", "memo", "account.init.other"),
            alerts.map { it.action },
        )
        assertEquals(listOf(Level.DANGER, Level.INFO, Level.INFO, Level.INFO, Level.WARNING), alerts.map { it.level })
        assertEquals(listOf(sent, sent), alerts.subList(1, 3).map { it.message })
        assertTrue(alerts.all { it.inVault })
        assertContains(alerts[4].message, "not the vault")
    }

    // ---------- the guarantee, on random proposals ----------

    private fun randomToken(r: Random, who: () -> SolanaPublicKey): Ix {
        val account = listOf(tokA, tokB, table).random(r)
        val owner = who()
        val other = who()
        return ix(
            when (r.nextInt(8)) {
                0 -> approve(owner)
                1 -> Token.SetAuthority(account, owner, AuthorityType.ACCOUNT_OWNER, listOf(me, vault, x, e).random(r), none).toInstruction()
                2 -> send(owner, account)
                3 -> Token.CloseAccount(account, other, owner, none).toInstruction()
                4 -> init(account, listOf(me, vault, x, e).random(r))
                5 -> Token.BurnChecked(account, usdc, owner, 5uL, 6u, none).toInstruction()
                6 -> Token.Revoke(account, owner, none).toInstruction()
                else -> Token.UnwrapLamports(account, other, owner, null, none).toInstruction()
            },
        )
    }

    private fun randomSystem(r: Random, who: () -> SolanaPublicKey): Ix {
        val owner = listOf(x, system, token).random(r)
        val named = listOf(me, vault, x, e).random(r)
        val space = le(r.nextInt(2).toULong())
        fun of(accounts: List<SolanaPublicKey>, data: ByteArray) = Ix(system, accounts + List(r.nextInt(2)) { who() }, data)
        return when (r.nextInt(7)) {
            0 -> of(listOf(who(), who()), le(0uL, 4) + le(sol5000) + space + owner.bytes)
            1 -> of(listOf(who()), le(1uL, 4) + owner.bytes)
            2 -> of(listOf(who(), who()), le(2uL, 4) + le(sol5000))
            3 -> of(listOf(who(), who()), le(13uL, 4) + le(sol5000) + space + owner.bytes)
            4 -> of(listOf(tokA, who()), le(5uL, 4) + le(sol5000))
            5 -> of(listOf(who()), le(6uL, 4) + named.bytes)
            else -> of(listOf(who()), le(8uL, 4) + le(9uL))
        }
    }

    @Test
    fun `whatever one reader sees alone is in the output, and mine as mine`() {
        val r = Random(20261221)
        repeat(3000) { case ->
            val signers = listOf(vault, me, x, e).shuffled(r).take(1 + r.nextInt(4))
            val who = { listOf(vault, me, x, e, table, table).random(r) }
            fun spares() = List(r.nextInt(3)) { who() }
            val ixs = List(1 + r.nextInt(2)) {
                when (r.nextInt(3)) {
                    0 -> randomSystem(r, who)
                    1 -> randomToken(r, who).let { Ix(it.program, it.accounts + spares(), it.data) }
                    else -> batch(List(1 + r.nextInt(3)) { randomToken(r, who) }, spares())
                }
            }
            val lost = r.nextInt(2) == 0 || vault !in signers
            val bytes = message(signers, ixs)
            val output = TransactionGuard.check(listOf(proposal(bytes, lost)), me)

            val readers = (if (lost) signers.filter { it !== me } else listOf(vault)).map { it to false } +
                (if (me in signers) listOf(me to true) else emptyList())
            val run = Run(GuardTexts.EN, me)
            // Together, as the output was read: what a payment says depends on the instructions around it.
            run.inOrder(VaultMessage.decode(bytes).instructions) { _, instruction ->
                val units = if (isTokenBatch(instruction)) readBatch(instruction).first else listOf(instruction)
                for (unit in units) for ((reader, asWallet) in readers) {
                    val names = instruction.accounts.any { it.publicKey.base58() == reader.base58() }
                    val involved = unit.accounts.any { it.publicKey.base58() == reader.base58() }
                    for (tableIsMe in listOf(false, names)) {
                        for (alone in run.checkOne(unit, reader, 0, 1, asWallet, tableIsMe)) {
                            val there = output.any {
                                it.action == alone.action && it.values == alone.values && it.level >= alone.level &&
                                    (!(asWallet && involved) || it.message == alone.message)
                            }
                            assertTrue(there, "case $case, lost=$lost: ${alone.message} missing from ${output.map { it.message }}")
                        }
                    }
                }
                emptyList<Unit>()
            }
        }
    }
}
