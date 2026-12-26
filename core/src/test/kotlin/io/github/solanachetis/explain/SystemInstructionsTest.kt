package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.squads.instructions.vaultTransactionCreateInstruction
import io.github.solanachetis.explain.generated.squads.types.VaultTransactionCreateArgs
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.read.ReadTransaction
import io.github.solanachetis.explain.squads.VaultMessage
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SystemInstructionsTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val me = key(1)
    private val other = key(66)
    private val account = key(2)
    private val third = key(3)
    private val system = SolanaPublicKey.from("11111111111111111111111111111111")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val token2022 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
    private val stake = SolanaPublicKey.from("Stake11111111111111111111111111111111111111")
    private val computeBudget = SolanaPublicKey.from("ComputeBudget111111111111111111111111111111")
    private fun short(k: SolanaPublicKey) = k.base58().let { "${it.take(4)}…${it.takeLast(4)}" }

    // ---------- instruction data, little-endian ----------

    private fun le(value: ULong, size: Int) = ByteArray(size) { (value shr (8 * it)).toByte() }
    private fun u32(v: Int) = le(v.toULong(), 4)
    private fun u64(v: ULong) = le(v, 8)
    private fun seed(s: String) = u64(s.length.toULong()) + s.encodeToByteArray()
    private fun ix(data: ByteArray, vararg accounts: SolanaPublicKey) =
        TransactionInstruction(system, accounts.map { AccountMeta(it, false, true) }, data)

    private val sol = 1_500_000_000uL
    private fun create(funder: SolanaPublicKey, new: SolanaPublicKey, owner: SolanaPublicKey, space: ULong = 165uL) =
        ix(u32(0) + u64(sol) + u64(space) + owner.bytes, funder, new)
    private fun assign(who: SolanaPublicKey, owner: SolanaPublicKey) = ix(u32(1) + owner.bytes, who)
    private fun send(from: SolanaPublicKey, to: SolanaPublicKey) = ix(u32(2) + u64(sol), from, to)
    private fun createWithSeed(funder: SolanaPublicKey, base: SolanaPublicKey, owner: SolanaPublicKey, space: ULong = 0uL) =
        ix(u32(3) + base.bytes + seed("stake:0") + u64(sol) + u64(space) + owner.bytes, funder, account, base)
    private fun advance(authority: SolanaPublicKey = me) = ix(u32(4), account, third, authority)
    private fun withdraw(to: SolanaPublicKey, authority: SolanaPublicKey = me) =
        ix(u32(5) + u64(sol), account, to, third, third, authority)
    private fun initialize(nonce: SolanaPublicKey, authority: SolanaPublicKey) = ix(u32(6) + authority.bytes, nonce, third, third)
    private fun authorize(newAuthority: SolanaPublicKey) = ix(u32(7) + newAuthority.bytes, account, me)
    private fun allocate(who: SolanaPublicKey, space: ULong = 80uL) = ix(u32(8) + u64(space), who)
    private fun allocateWithSeed(who: SolanaPublicKey, base: SolanaPublicKey, owner: SolanaPublicKey = other, space: ULong = 80uL) =
        ix(u32(9) + base.bytes + seed("a") + u64(space) + owner.bytes, who, base)
    private fun prefunded(who: SolanaPublicKey, space: ULong) = ix(u32(13) + u64(0uL) + u64(space) + system.bytes, who)
    private fun assignWithSeed(base: SolanaPublicKey, who: SolanaPublicKey = account) =
        ix(u32(10) + base.bytes + seed("a") + other.bytes, who, base)
    private fun transferWithSeed(base: SolanaPublicKey, to: SolanaPublicKey) =
        ix(u32(11) + u64(sol) + seed("a") + system.bytes, account, base, to)
    private fun upgrade() = ix(u32(12), account)

    private fun proposal(message: VaultMessage) = vaultTransactionCreateInstruction(
        key(4), key(41), me, me,
        VaultTransactionCreateArgs(vaultIndex = 0u, ephemeralSigners = 0u, transactionMessage = message.encode(), memo = null),
    )

    private fun alerts(vararg ixs: TransactionInstruction) = TransactionGuard.check(ixs.toList(), me)
    private fun assertOne(ix: TransactionInstruction, level: Level, action: String, vararg contains: String) {
        val alert = alerts(ix).single()
        assertEquals(action, alert.action, alert.message)
        assertEquals(level, alert.level, alert.message)
        contains.forEach { assertContains(alert.message, it) }
    }
    private fun assertSilent(ix: TransactionInstruction) = assertEquals(emptyList(), alerts(ix))

    // ---------- creating accounts ----------

    @Test
    fun `create account shows the SOL it costs`() {
        assertOne(create(me, account, system, space = 0uL), Level.INFO, "sys.createAccount", "1.5 SOL", short(account), "System")
        // Nothing sets these up: whoever does it first controls the SOL.
        assertOne(create(me, account, system), Level.WARNING, "sys.createAccount", "1.5 SOL", short(account), "System")
        assertOne(create(me, account, token), Level.WARNING, "sys.createAccount", "program Token)")
        assertOne(create(me, account, token2022), Level.WARNING, "sys.createAccount", "Token-2022")
        assertOne(create(me, account, stake), Level.WARNING, "sys.createAccount", "Solana Stake")
        assertOne(create(me, account, other), Level.WARNING, "sys.createAccount", "1.5 SOL", short(other))
    }

    @Test
    fun `create account with seed`() {
        assertOne(createWithSeed(me, me, system), Level.INFO, "sys.createAccount", "1.5 SOL", short(account), "System")
        assertOne(createWithSeed(me, me, system, space = 200uL), Level.WARNING, "sys.createAccount", "1.5 SOL", short(account))
        assertOne(createWithSeed(me, me, other), Level.WARNING, "sys.createAccount", "1.5 SOL", short(other))
    }

    @Test
    fun `an account someone else creates is told neutrally`() {
        assertOne(create(third, account, system), Level.INFO, "sys.createAccount", short(third), "1.5 SOL")
        assertOne(createWithSeed(third, me, other), Level.UNCHECKED, "sys.createAccount", short(third))
    }

    @Test
    fun `creating my own wallet account for a program hands it over`() {
        assertOne(create(third, me, other), Level.DANGER, "assign.mine", short(other))
        assertOne(create(third, me, system, space = 0uL), Level.UNCHECKED, "sys.createAccount")
    }

    // ---------- nonces ----------

    @Test
    fun `durable nonce`() {
        assertOne(advance(), Level.WARNING, "sys.nonce.advance")
        assertOne(advance(other), Level.WARNING, "sys.nonce.advance")
        assertEquals("This transaction does not expire: it could be sent much later, even months from now.", alerts(advance()).single().message)
        assertEquals(
            "Cette transaction n'expire pas : elle pourrait être envoyée bien plus tard, même dans plusieurs mois.",
            TransactionGuard.check(listOf(advance()), me, GuardTexts.FR).single().message,
        )
    }

    @Test
    fun `withdraw from a nonce account`() {
        assertOne(withdraw(me), Level.INFO, "sys.nonce.withdraw", "1.5 SOL")
        assertOne(withdraw(other), Level.WARNING, "sys.nonce.withdraw", "1.5 SOL", short(other))
        assertOne(withdraw(other, authority = third), Level.WARNING, "sys.nonce.withdraw")
    }

    @Test
    fun `giving a nonce authority away`() {
        assertOne(authorize(other), Level.WARNING, "sys.nonce.authority", short(account), short(other))
        assertOne(authorize(me), Level.INFO, "sys.nonce.authority", short(account))
    }

    @Test
    fun `initializing a nonce account`() {
        assertSilent(initialize(account, me))
        assertOne(initialize(account, other), Level.INFO, "sys.nonce.initialize", short(other))
        assertOne(initialize(me, other), Level.DANGER, "sys.nonce.initialize", short(other), "yours")
        assertSilent(upgrade())
    }

    // ---------- allocating, assigning and sending with a seed ----------

    @Test
    fun `allocating is silent unless it touches my wallet`() {
        assertSilent(allocate(account))
        assertSilent(allocateWithSeed(account, third))
        // It also gives the account to a program: with my key as base, that is my money.
        assertOne(allocateWithSeed(account, me), Level.WARNING, "sys.allocate", short(account), short(other), "YOU")
        assertOne(allocateWithSeed(me, third), Level.DANGER, "assign.mine", short(other))
        assertOne(allocateWithSeed(me, third, space = 0uL), Level.DANGER, "assign.mine", short(other))
    }

    /** Every way to reserve [space] on the account [who] while it stays with the System program. */
    private fun reserving(who: SolanaPublicKey, space: ULong) = listOf(
        allocate(who, space), allocateWithSeed(who, third, system, space), prefunded(who, space),
    )

    /** Then anyone, without my signature, makes the 80 bytes a nonce account of theirs and withdraws everything. */
    @Test
    fun `reserving space on my own account is a danger, in a vault too`() {
        val en = "it can no longer send SOL the usual way, and someone else could take control of it and withdraw all its SOL."
        val fr = "il ne pourra plus envoyer de SOL normalement, et quelqu'un d'autre pourrait en prendre le contrôle et retirer tous ses SOL."
        for (space in listOf(1uL, 80uL, ULong.MAX_VALUE)) {
            for (ix in reserving(me, space) + create(third, me, system, space)) assertSentences(
                ix, inVault = false, Level.DANGER, "sys.allocate",
                "Reserves data space on the account ${short(me)}, which is yours: $en",
                "Réserve de la place pour des données sur le compte ${short(me)}, qui est le tien : $fr",
            )
            for (ix in reserving(vault, space) + create(third, vault, system, space)) assertSentences(
                ix, inVault = true, Level.DANGER, "sys.allocate",
                "Reserves data space on the account ${short(vault)}, which is the vault itself: $en",
                "Réserve de la place pour des données sur le compte ${short(vault)}, qui est le coffre lui-même : $fr",
            )
        }
    }

    @Test
    fun `reserving no space changes nothing`() {
        for (ix in listOf(allocate(me, 0uL), allocateWithSeed(me, third, system, 0uL))) assertSilent(ix)
        assertTrue(alerts(prefunded(me, 0uL)).none { it.action == "sys.allocate" })
        // An account derived from my key, left empty and with the System program: as it was.
        assertSilent(allocateWithSeed(account, me, system, 0uL))
        val inVault = proposal(VaultMessage.compile(vault, listOf(allocateWithSeed(account, vault, system, 0uL))))
        assertEquals(listOf("squads.vault.nothing"), alerts(inVault).map { it.action })
        // Space, or another owner, does change it.
        assertOne(allocateWithSeed(account, me, system, 1uL), Level.WARNING, "sys.allocate", short(account), "System", "YOU")
        assertOne(allocateWithSeed(account, me, other, 0uL), Level.WARNING, "sys.allocate", short(account), short(other), "YOU")
    }

    @Test
    fun `assign with seed`() {
        assertOne(assignWithSeed(me), Level.WARNING, "sys.assignWithSeed", short(account), short(other), "YOU")
        assertOne(assignWithSeed(third), Level.WARNING, "sys.assignWithSeed", short(account), short(other))
        assertOne(assignWithSeed(third, who = me), Level.DANGER, "assign.mine", short(other))
    }

    @Test
    fun `transfer with seed`() {
        assertOne(transferWithSeed(me, other), Level.INFO, "sys.transferWithSeed", "1.5 SOL", short(account), short(other), "YOU")
        assertOne(transferWithSeed(third, me), Level.INFO, "sys.transferWithSeed", "1.5 SOL", short(me))
    }

    // ---------- inside a vault proposal the vault is the wallet ----------

    @Test
    fun `a vault proposal is read from the vault's side`() {
        val vault = vaultOf(key(4))
        fun inside(ix: TransactionInstruction) = proposal(VaultMessage.compile(vault, listOf(ix)))
        fun line(ix: TransactionInstruction) = alerts(inside(ix)).single()
        val sent = line(transferWithSeed(vault, other))
        assertContains(sent.message, "the vault itself")
        val advanced = line(advance(vault))
        assertEquals("sys.nonce.advance", advanced.action)
        assertEquals(Level.WARNING, advanced.level)
        assertEquals(false, "does not expire" in advanced.message, advanced.message)
        assertEquals(Level.DANGER, line(initialize(vault, other)).level)
        assertEquals(Level.WARNING, line(withdraw(me, authority = vault)).level)
    }

    // ---------- who gets the SOL, and whose wallet the sentence is about ----------

    private val vault = vaultOf(key(4))

    /** The full sentence about [ix], signed by [me] or, when [inVault], proposed to a vault. */
    private fun assertSentences(ix: TransactionInstruction, inVault: Boolean, level: Level, action: String, en: String, fr: String) {
        val top = if (inVault) proposal(VaultMessage.compile(vault, listOf(ix))) else ix
        for ((texts, expected) in listOf(GuardTexts.EN to en, GuardTexts.FR to fr)) {
            val alert = TransactionGuard.check(listOf(top), me, texts).single()
            val prefix = if (inVault) texts.t("squads.vault.prefix") else ""
            assertEquals(prefix + expected, alert.message)
            assertEquals(level, alert.level)
            assertEquals(action, alert.action)
        }
    }

    private fun create500(funder: SolanaPublicKey, owner: SolanaPublicKey) =
        ix(u32(0) + u64(500_000_000_000uL) + u64(0uL) + owner.bytes, funder, account)

    @Test
    fun `an account for someone else's key is told as a payment`() = assertSentences(
        create500(me, system), inVault = false, Level.INFO, "sys.createAccount",
        "Takes 500 SOL out of your wallet and puts it into a new account ${short(account)} (program System). " +
            "Whoever holds the key of that account controls this SOL.",
        "Sort 500 SOL de ton wallet et les place dans un nouveau compte ${short(account)} (programme System). " +
            "La personne qui détient la clé de ce compte contrôle ces SOL.",
    )

    @Test
    fun `an account derived from a foreign base names the base`() = assertSentences(
        createWithSeed(me, third, system), inVault = false, Level.INFO, "sys.createAccount",
        "Takes 1.5 SOL out of your wallet and puts it into a new account ${short(account)} (program System). " +
            "Whoever holds the key of the address ${short(third)} controls this SOL.",
        "Sort 1,5 SOL de ton wallet et les place dans un nouveau compte ${short(account)} (programme System). " +
            "La personne qui détient la clé de l'adresse ${short(third)} contrôle ces SOL.",
    )

    @Test
    fun `an account derived from my own key stays calm`() = assertSentences(
        createWithSeed(me, me, system), inVault = false, Level.INFO, "sys.createAccount",
        "Puts 1.5 SOL into a new account ${short(account)}, which will belong to the program System.",
        "Place 1,5 SOL dans un nouveau compte ${short(account)}, qui appartiendra au programme System.",
    )

    @Test
    fun `an account for another program that nothing sets up says who can take the SOL`() = assertSentences(
        create500(me, token), inVault = false, Level.WARNING, "sys.createAccount",
        "Takes 500 SOL out of your wallet and puts it into a new account ${short(account)} (program Token). " +
            "Nothing seen here guarantees that only your wallet will control this account: someone else could take control of it, and of this SOL.",
        "Sort 500 SOL de ton wallet et les place dans un nouveau compte ${short(account)} (programme Token). " +
            "Rien ici ne garantit que seul ton wallet contrôlera ce compte : quelqu'un d'autre pourrait en prendre le contrôle, et garder ces SOL.",
    )

    @Test
    fun `an account set up in my name in the same transaction stays calm`() {
        val setUp = TransactionInstruction(token, listOf(account, other).map { AccountMeta(it, false, true) }, byteArrayOf(18) + me.bytes)
        val alert = alerts(create500(me, token), setUp).single()
        assertEquals(Level.INFO, alert.level)
        assertContains(alert.message, "This SOL only comes back if that account is set up in your wallet's name.")
    }

    @Test
    fun `inside a vault the payment is the vault's`() {
        assertSentences(
            create500(vault, system), inVault = true, Level.INFO, "sys.createAccount",
            "Takes 500 SOL out of the vault and puts it into a new account ${short(account)} (program System). " +
                "Whoever holds the key of that account controls this SOL.",
            "Sort 500 SOL du coffre et les place dans un nouveau compte ${short(account)} (programme System). " +
                "La personne qui détient la clé de ce compte contrôle ces SOL.",
        )
        assertSentences(
            createWithSeed(vault, third, system), inVault = true, Level.INFO, "sys.createAccount",
            "Takes 1.5 SOL out of the vault and puts it into a new account ${short(account)} (program System). " +
                "Whoever holds the key of the address ${short(third)} controls this SOL.",
            "Sort 1,5 SOL du coffre et les place dans un nouveau compte ${short(account)} (programme System). " +
                "La personne qui détient la clé de l'adresse ${short(third)} contrôle ces SOL.",
        )
        assertSentences(
            create500(vault, token), inVault = true, Level.WARNING, "sys.createAccount",
            "Takes 500 SOL out of the vault and puts it into a new account ${short(account)} (program Token). " +
                "Nothing seen here guarantees that only the vault will control this account: someone else could take control of it, and of this SOL.",
            "Sort 500 SOL du coffre et les place dans un nouveau compte ${short(account)} (programme Token). " +
                "Rien ici ne garantit que seul le coffre contrôlera ce compte : quelqu'un d'autre pourrait en prendre le contrôle, et garder ces SOL.",
        )
    }

    @Test
    fun `taking control of a nonce account`() {
        // Whether the authority was already mine or someone else's, the sentence is true.
        for (current in listOf(me, third)) assertSentences(
            ix(u32(7) + me.bytes, account, current), inVault = false, Level.INFO, "sys.nonce.authority",
            "Puts the nonce account ${short(account)} under your control.",
            "Met le compte nonce ${short(account)} sous ton contrôle.",
        )
        assertSentences(
            ix(u32(7) + vault.bytes, account, vault), inVault = true, Level.INFO, "sys.nonce.authority",
            "Puts the nonce account ${short(account)} under the control of the vault itself.",
            "Met le compte nonce ${short(account)} sous le contrôle du coffre lui-même.",
        )
    }

    @Test
    fun `no sentence about a vault says you`() {
        val you = Regex("(?<![\\p{L}])(you|your|tu|ton|ta|tes|toi|te)(?![\\p{L}])", RegexOption.IGNORE_CASE)
        val ixs = listOf(
            create500(vault, system), createWithSeed(vault, vault, system), advance(vault), withdraw(vault, vault),
            withdraw(other, vault), initialize(account, other), initialize(vault, other), ix(u32(7) + vault.bytes, account, vault),
            allocate(vault), allocateWithSeed(account, vault), assignWithSeed(vault), transferWithSeed(vault, other),
        )
        for (texts in listOf(GuardTexts.EN, GuardTexts.FR)) for (ix in ixs) {
            val message = TransactionGuard.check(listOf(proposal(VaultMessage.compile(vault, listOf(ix)))), me, texts).single().message
            assertEquals(null, you.find(message)?.value, message)
        }
    }

    // ---------- data ----------

    private val all get() = listOf(
        create(me, account, system), assign(me, other), send(me, other), createWithSeed(me, me, other), advance(),
        withdraw(other), initialize(account, other), authorize(other), allocate(me), allocateWithSeed(account, me),
        assignWithSeed(me), transferWithSeed(me, other), upgrade(),
    )

    private fun TransactionInstruction.withData(data: ByteArray) = TransactionInstruction(programId, accounts, data)

    @Test
    fun `extra trailing bytes do not hide an instruction`() {
        for (ix in all) {
            val longer = ix.withData(ix.data + 7)
            assertEquals(alerts(ix), alerts(longer), "discriminator ${ix.data[0]}")
        }
    }

    @Test
    fun `malformed data stays a warning`() {
        for (ix in all) for (length in 0 until ix.data.size) {
            val alert = alerts(ix.withData(ix.data.copyOf(length))).single()
            assertEquals(Level.WARNING, alert.level, "discriminator ${ix.data[0]} cut at $length: ${alert.message}")
        }
        assertOne(ix(u32(11) + 1, account, me, other), Level.WARNING, "system.unreadable")
    }

    @Test
    fun `missing accounts stay a warning`() {
        for (ix in all.filter { it.data[0].toInt() != 4 }) {
            val alert = alerts(TransactionInstruction(system, emptyList(), ix.data)).single()
            assertEquals(Level.WARNING, alert.level, "discriminator ${ix.data[0]}: ${alert.message}")
        }
    }

    @Test
    fun `a crafted seed length is not believed`() {
        for (length in listOf(33uL, 1000uL, Int.MAX_VALUE.toULong(), 1uL shl 63, ULong.MAX_VALUE)) {
            val bytes = u64(length) + ByteArray(100)
            for (data in listOf(u32(3) + me.bytes + bytes, u32(9) + me.bytes + bytes, u32(10) + me.bytes + bytes, u32(11) + u64(1uL) + bytes)) {
                assertOne(ix(data, account, me, other), Level.WARNING, "system.unreadable")
            }
        }
    }

    @Test
    fun `an unknown discriminator is a warning`() {
        for (n in listOf(14, 255, -1)) assertOne(ix(u32(n) + ByteArray(48), account, me), Level.WARNING, "system.unreadable")
    }

    @Test
    fun `french sentences`() {
        val fr = TransactionGuard.check(all, me, GuardTexts.FR)
        assertEquals(alerts(*all.toTypedArray()).map { it.level to it.action }, fr.map { it.level to it.action })
        assertContains(fr.first().message, "1,5 SOL")
    }

    // ---------- priority fee ----------

    private fun budget(tag: Int, value: ULong, size: Int) =
        TransactionInstruction(computeBudget, emptyList(), byteArrayOf(tag.toByte()) + le(value, size))
    private fun price(microLamports: ULong) = budget(3, microLamports, 8)
    private fun limit(units: ULong) = budget(2, units, 4)

    private fun read(ixs: List<TransactionInstruction>, payer: SolanaPublicKey = me, version: String = "legacy", fee: ULong? = null) =
        ReadTransaction(
            version, payer, ixs, usesLookupTables = false, signers = listOf(payer),
            lookups = emptyList(), priorityFeeLamports = fee,
        )
    private fun fees(read: ReadTransaction, texts: GuardTexts = GuardTexts.EN) =
        TransactionExplainer.explain(read, me, texts).lines.filter { it.action == "fee.priority.high" }
    private fun assertFee(read: ReadTransaction, amount: String?) {
        val lines = fees(read)
        if (amount == null) return assertEquals(emptyList(), lines)
        val line = lines.single()
        assertEquals(Level.WARNING, line.level)
        assertEquals(-1, line.instruction)
        assertEquals(listOf(amount), line.values)
        assertContains(line.text, "$amount SOL")
    }

    @Test
    fun `a high priority fee is a warning`() {
        // 1,000,000 units at 10,000,000 micro-lamports each: exactly 0.01 SOL.
        assertFee(read(listOf(limit(1_000_000uL), price(10_000_000uL))), null)
        assertFee(read(listOf(limit(1_000_000uL), price(10_000_001uL))), "0.010000001")
        // Rounded up to the next lamport.
        assertFee(read(listOf(limit(1uL), price(10_000_000_000_001uL))), "0.010000001")
        // No limit: 200,000 units per other instruction, at most 1,400,000.
        assertFee(read(listOf(price(50_000_000uL), send(me, other))), null)
        assertFee(read(listOf(price(50_000_001uL), send(me, other))), "0.010000001")
        assertFee(read(listOf(price(10_000_000uL)) + List(20) { send(me, other) }), "0.014")
        // A limit above the maximum counts as the maximum.
        assertFee(read(listOf(limit(4_000_000_000uL), price(10_000_000uL))), "0.014")
        assertFee(read(listOf(price(ULong.MAX_VALUE), limit(1_400_000uL))), "18446744073.709551615")
        assertFee(read(listOf(price(ULong.MAX_VALUE))), null) // nothing but fee settings: no units to pay for
    }

    @Test
    fun `the priority fee of a v1 header`() {
        assertFee(read(listOf(send(me, other)), version = "v1", fee = 10_000_000uL), null)
        assertFee(read(listOf(send(me, other)), version = "v1", fee = 10_000_001uL), "0.010000001")
        assertFee(read(emptyList(), version = "v1", fee = ULong.MAX_VALUE), "18446744073.709551615")
        // v1 ignores ComputeBudget instructions (SIMD-0385).
        assertFee(read(listOf(limit(1_400_000uL), price(ULong.MAX_VALUE)), version = "v1"), null)
    }

    @Test
    fun `the priority fee concerns only the one who pays it`() {
        val expensive = listOf(limit(1_400_000uL), price(1_000_000_000uL))
        assertFee(read(expensive, payer = other), null)
        assertFee(read(emptyList(), payer = other, version = "v1", fee = ULong.MAX_VALUE), null)
        // Inside a vault proposal, ComputeBudget instructions do nothing.
        val proposal = proposal(VaultMessage.compile(vaultOf(key(4)), expensive))
        assertFee(read(listOf(proposal)), null)
        assertContains(fees(read(expensive), GuardTexts.FR).single().text, "1,4 SOL")
        // With the warning there, no "nothing was recognized" line.
        assertEquals(1, TransactionExplainer.explain(read(expensive), me, GuardTexts.EN).lines.size)
    }
}
