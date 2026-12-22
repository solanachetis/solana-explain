package io.github.solanachetis.explain

import com.solana.publickey.SolanaPublicKey
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Transactions taken from mainnet and devnet, with the people's addresses, signatures and memos replaced by
 * tools/anonymize.mjs. Which lines, levels, amounts and accounts are expected was worked out from the server's decoding,
 * or by hand for Squads; the wording is the library's.
 */
class RealTransactionsTest {
    private val samples = Json.parseToJsonElement(javaClass.getResource("/real/transactions.json")!!.readText())
        .jsonArray.map { it.jsonObject }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun `every sentence is the expected one, in English`() = check(Language.EN, "en")

    @Test
    fun `every sentence is the expected one, in French`() = check(Language.FR, "fr")

    private fun check(language: Language, key: String) {
        val expected = samples.flatMap { sample ->
            sample.getValue("lines").jsonArray.map { it.jsonObject }
                .map { "${sample.text("name")} ${it.text("level")} ${it.text("action")} ${it.text(key)}" }
        }
        val actual = samples.flatMap { sample ->
            val bytes = Base64.decode(sample.text("transaction"))
            TransactionExplainer.explain(bytes, SolanaPublicKey.from(sample.text("wallet")), language).lines
                .map { "${sample.text("name")} ${it.level} ${it.action} ${it.text}" }
        }
        // One sentence per row, so that a failure shows which.
        assertEquals(expected.joinToString("\n"), actual.joinToString("\n"))
    }
}
