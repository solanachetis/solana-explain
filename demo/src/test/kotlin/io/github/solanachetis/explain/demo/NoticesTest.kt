package io.github.solanachetis.explain.demo

import io.github.solanachetis.explain.compose.SendOutcome
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NoticesTest {
    private val failures = listOf(
        SendOutcome.CancelledByUser,
        SendOutcome.DeclinedInWallet,
        SendOutcome.NoWalletFound,
        SendOutcome.WalletMismatch,
        SendOutcome.Failed(IOException(), mayHaveBeenSent = false),
        SendOutcome.Failed(IOException(), mayHaveBeenSent = true),
    )

    @Test
    fun `every outcome has its own message`() {
        val all = (failures + SendOutcome.Sent("x")).map { noticeFor(it, example = false).text }
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun `an example that reaches the wallet says that nothing was signed`() {
        assertEquals(R.string.example_wallet_mismatch, noticeFor(SendOutcome.WalletMismatch, example = true).text)
        assertEquals(R.string.example_declined, noticeFor(SendOutcome.DeclinedInWallet, example = true).text)
    }

    @Test
    fun `addresses and signatures are shortened`() {
        assertEquals("EkSn…KN1N", shortened("EkSnNWid2cvwEVnVx9aBqawnmiCNiDgp3gUdkDPTKN1N"))
        assertEquals("5xYz…9abc", noticeFor(SendOutcome.Sent("5xYz1111111111111111119abc"), example = false).detail)
    }

    @Test
    fun `the whole signature goes with the short one, to be copied`() {
        val signature = "5xYz1111111111111111119abc"
        val sent = noticeFor(SendOutcome.Sent(signature), example = false)
        assertEquals(signature, sent.signature)
        for (result in Confirmation.entries) {
            val notice = confirmationNotice(result, signature)
            assertEquals("5xYz…9abc", notice.detail, "$result")
            assertEquals(signature, notice.signature, "$result")
        }
        for (outcome in failures) assertNull(noticeFor(outcome, example = false).signature, "$outcome")
    }
}
