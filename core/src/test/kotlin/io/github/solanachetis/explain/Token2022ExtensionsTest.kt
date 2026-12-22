package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.generated.token.instructions.parseTokenInstruction
import io.github.solanachetis.explain.generated.token.instructions.unwrapLamportsInstruction
import io.github.solanachetis.explain.generated.token.instructions.withdrawExcessLamportsInstruction
import io.github.solanachetis.explain.guard.Alert
import io.github.solanachetis.explain.guard.GuardTexts
import io.github.solanachetis.explain.guard.Token2022Ix
import io.github.solanachetis.explain.guard.TransactionGuard
import io.github.solanachetis.explain.guard.parseToken2022Extension
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class Token2022ExtensionsTest {
    private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
    private val t22 = SolanaPublicKey.from("TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb")
    private val token = SolanaPublicKey.from("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
    private val usdc = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val me = key(1)
    private val other = key(9)

    private fun ix(data: ByteArray, vararg accounts: SolanaPublicKey, programId: SolanaPublicKey = t22) =
        TransactionInstruction(programId, accounts.map { AccountMeta(it, false, false) }, data)

    private fun data(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }
    private fun le64(v: Long) = ByteArray(8) { (v shr (8 * it)).toByte() }
    private fun transferData(amount: Long, decimals: Int, fee: Long) =
        data(26, 1) + le64(amount) + data(decimals) + le64(fee)

    private fun transfer(mint: SolanaPublicKey, authority: SolanaPublicKey) =
        ix(transferData(2_500_000, 6, 10_000), key(2), mint, key(3), authority)

    private fun check(i: TransactionInstruction, texts: GuardTexts = GuardTexts.EN) = TransactionGuard.check(listOf(i), me, texts)
    private fun List<Alert>.one(level: Level, action: String): String {
        assertEquals(1, size, "expected one alert, got $this")
        assertEquals(level, single().level, single().message)
        assertEquals(action, single().action)
        return single().message
    }

    @Test
    fun parsesTheOfficialVectors() {
        val vectors = Json.parseToJsonElement(javaClass.getResource("/token2022-vectors.json")!!.readText()).jsonArray
        val types = vectors.map { it.jsonObject }.map { vector ->
            fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
            val expect = vector.getValue("expect").jsonObject
            fun address(name: String) = expect.text(name)
            val accounts = vector.getValue("accounts").jsonArray.map { SolanaPublicKey.from(it.jsonPrimitive.content) }
            val instruction = ix(
                Base64.decode(vector.text("data")), *accounts.toTypedArray(),
                programId = SolanaPublicKey.from(vector.text("programId")),
            )
            val name = vector.text("name")
            assertNull(parseTokenInstruction(instruction, programId = t22), "$name is read by the base parser")
            when (val parsed = parseToken2022Extension(instruction)) {
                is Token2022Ix.TransferCheckedWithFee -> {
                    assertEquals("transferCheckedWithFee", expect.text("type"), name)
                    assertEquals(address("source"), parsed.source.base58(), name)
                    assertEquals(address("mint"), parsed.mint.base58(), name)
                    assertEquals(address("destination"), parsed.destination.base58(), name)
                    assertEquals(address("authority"), parsed.authority.base58(), name)
                    assertEquals(expect.text("amount").toULong(), parsed.amount, name)
                    assertEquals(expect.text("decimals").toInt(), parsed.decimals.toInt(), name)
                    assertEquals(expect.text("fee").toULong(), parsed.fee, name)
                }
                is Token2022Ix.CpiGuard -> {
                    assertEquals("cpiGuard", expect.text("type"), name)
                    assertEquals(address("account"), parsed.account.base58(), name)
                    assertEquals(address("owner"), parsed.owner.base58(), name)
                    assertEquals(expect.text("enable").toBooleanStrict(), parsed.enable, name)
                }
                is Token2022Ix.Reallocate -> {
                    assertEquals("reallocate", expect.text("type"), name)
                    assertEquals(address("account"), parsed.account.base58(), name)
                    assertEquals(address("owner"), parsed.owner.base58(), name)
                }
                else -> error("$name parsed as $parsed")
            }
            expect.text("type")
        }
        assertEquals(setOf("transferCheckedWithFee", "cpiGuard", "reallocate"), types.toSet())
    }

    @Test
    fun transferWithFeeIsInfo() {
        val message = check(transfer(key(4), me)).one(Level.INFO, "t22.transferWithFee")
        // The amount sent and the fee must not be swapped.
        assertTrue(message.startsWith("Sends 2.5 unrecognized tokens"), message)
        assertTrue("A transfer fee of 0.01 unrecognized tokens" in message, message)
        assertTrue(key(4).base58().take(4) in message, message)
        assertTrue(key(3).base58().take(4) in message, message)
        val known = check(transfer(usdc, me), GuardTexts.FR).one(Level.INFO, "t22.transferWithFee")
        assertTrue(known.startsWith("Envoie 2,5 USDC à ") && "Des frais de transfert de 0,01 USDC" in known, known)
    }

    @Test
    fun someoneElsesTransferWithFeeIsNotYourBusiness() {
        assertEquals(emptyList(), check(transfer(usdc, other)))
    }

    @Test
    fun disablingTheCpiGuardOnMyAccountIsAWarning() {
        val off = check(ix(data(34, 1), key(2), me)).one(Level.WARNING, "t22.cpiGuard.disabled")
        assertTrue("behind your back" in off, off)
        check(ix(data(34, 0), key(2), me)).one(Level.INFO, "t22.cpiGuard.enabled")
        val french = check(ix(data(34, 1), key(2), me), GuardTexts.FR).one(Level.WARNING, "t22.cpiGuard.disabled")
        assertTrue("dans ton dos" in french, french)
        assertEquals(emptyList(), check(ix(data(34, 1), key(2), other)))
        // The program ignores bytes after the two it reads: the guard is turned off all the same.
        check(ix(data(34, 1, 0), key(2), me)).one(Level.WARNING, "t22.cpiGuard.disabled")
    }

    @Test
    fun reallocatingMyAccountIsInfo() {
        val system = SolanaPublicKey.from("11111111111111111111111111111111")
        check(ix(data(29, 11, 0), key(2), me, system, me)).one(Level.INFO, "t22.reallocate")
        assertEquals(emptyList(), check(ix(data(29, 11, 0), key(2), other, system, other)))
    }

    @Test
    fun otherExtensionFamiliesStayUnchecked() {
        check(ix(data(27, 0))).one(Level.UNCHECKED, "t22.extension.unchecked")
        check(ix(data(27, 0), key(2), me), GuardTexts.FR).one(Level.UNCHECKED, "t22.extension.unchecked")
        check(ix(data(26, 5, 0, 0), key(4), me)).one(Level.UNCHECKED, "t22.extension.unchecked")
        check(ix(data(34, 2), key(2), me)).one(Level.UNCHECKED, "t22.extension.unchecked")
        // Token metadata instructions start with 8 bytes of their own, outside every family.
        check(ix(data(215, 228, 166, 228, 84, 100, 86, 123), key(4), me)).one(Level.UNCHECKED, "t22.extension.unchecked")
    }

    @Test
    fun malformedExtensionsAreNeitherSilentNorFatal() {
        val whole = transferData(1, 0, 0)
        val broken = (1 until whole.size).map { ix(whole.copyOf(it), key(2), usdc, key(3), me) } + listOf(
            ix(whole, key(2), usdc, key(3)),
            ix(data(34), key(2), me),
            ix(data(34, 1), key(2)),
            ix(data(34, 1)),
            ix(data(29, 11, 0), key(2), me, me),
            ix(data(29)),
        )
        for (instruction in broken) {
            check(instruction).one(Level.UNCHECKED, "t22.extension.unchecked")
        }
        assertNull(parseToken2022Extension(ix(ByteArray(0))))
        check(ix(ByteArray(0))).one(Level.UNCHECKED, "token2022.unreadable")
    }

    /** The base parser runs first: what it can read must never be an extension, and the reverse. */
    @Test
    fun baseInstructionsAreNeverExtensions() {
        val baseAbove26 = listOf(
            withdrawExcessLamportsInstruction(key(2), key(3), me, programId = t22),
            unwrapLamportsInstruction(key(2), key(3), me, amount = 5uL, programId = t22),
            ix(data(255)),
        )
        for (instruction in baseAbove26) {
            assertNotNull(parseTokenInstruction(instruction, programId = t22))
            assertNull(parseToken2022Extension(instruction))
        }
        for (first in 0..255) {
            val instruction = ix(data(first, 0), key(2), key(3), me, me)
            val isExtension = first >= 26 && first !in setOf(38, 45, 255)
            assertEquals(isExtension, parseToken2022Extension(instruction) != null, "first byte $first")
            if (isExtension) assertNull(parseTokenInstruction(instruction, programId = t22), "first byte $first")
        }
        // One the base parser cannot read (too few accounts) is still not passed off as an extension.
        check(ix(data(38), key(2))).one(Level.UNCHECKED, "token2022.unreadable")
    }

    @Test
    fun theSameBytesOnTheOldTokenProgramAreNotReadAsExtensions() {
        for (bytes in listOf(transferData(1, 0, 0), data(34, 1), data(29, 11, 0), data(27, 0))) {
            val instruction = ix(bytes, key(2), me, key(3), me, programId = token)
            assertNull(parseToken2022Extension(instruction))
            check(instruction).one(Level.WARNING, "token.unreadable")
        }
    }

    /** A TransferChecked with [extra] accounts after the four of its own: what a transfer hook needs. */
    private fun checked(extra: Int, authority: SolanaPublicKey, programId: SolanaPublicKey = t22) = ix(
        data(12) + le64(2_500_000) + data(6),
        key(2), usdc, key(3), authority, *Array(extra) { key(40 + it) }, programId = programId,
    )

    @Test
    fun aTransferThatCanRunAHookIsUncheckedWhoeverSigns() {
        val withFee = fun(authority: SolanaPublicKey) =
            ix(transferData(2_500_000, 6, 10_000), key(2), usdc, key(3), authority, key(40))
        for (authority in listOf(me, other)) {
            for (instruction in listOf(checked(1, authority), checked(3, authority), withFee(authority))) {
                val line = check(instruction).single { it.action == "t22.hook" }
                assertEquals(Level.UNCHECKED, line.level)
            }
        }
        // The line comes with the usual one, not instead of it.
        assertEquals(listOf("t22.hook", "transfer.checked"), check(checked(1, me)).map { it.action })
        assertEquals(listOf("t22.hook"), check(checked(1, other)).map { it.action })
        assertEquals(
            "Ce jeton peut lancer son propre programme à chaque transfert : impossible de vérifier ici ce qu'il ferait.",
            check(checked(1, other), GuardTexts.FR).single().message,
        )
    }

    @Test
    fun noHookWithoutMoreAccountsOrOnTheOldTokenProgram() {
        assertEquals(listOf("transfer.checked"), check(checked(0, me)).map { it.action })
        assertEquals(listOf("t22.transferWithFee"), check(transfer(usdc, me)).map { it.action })
        assertEquals(listOf("transfer.checked"), check(checked(1, me, programId = token)).map { it.action })
    }
}
