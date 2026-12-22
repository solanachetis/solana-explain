package io.github.solanachetis.explain.compose

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.solana.programs.MemoProgram
import com.solana.programs.SystemProgram
import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.TransactionInstruction
import io.github.solanachetis.explain.BalanceChange
import io.github.solanachetis.explain.Explanation
import io.github.solanachetis.explain.Language
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.Line
import io.github.solanachetis.explain.SimulationStatus
import io.github.solanachetis.explain.Source
import io.github.solanachetis.explain.TransactionExplainer
import io.github.solanachetis.explain.generated.token.instructions.approveCheckedInstruction
import io.github.solanachetis.explain.guard.GuardTexts
import java.math.BigDecimal
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

// Both wrap in every window here, so that a line limit or an ellipsis would cut them.
private const val TOP = "If approved, the vault: sends 1,000,000 unrecognized tokens (EPjF…Dt1v) to 7xKX…gAsU, " +
    "and lets 9aBc…Zz9z spend the rest without asking again."
private const val LAST_WARNING = "Warning number 8 about what the proposal would do, long enough to need a second " +
    "line even on a wide window held sideways."
private const val LAST = "The very last warning of this transaction, about your own wallet."

/** What the list ends with: the harmless lines come after everything else. */
private const val END = "Information number 7."

private fun line(level: Level, text: String, inVault: Boolean) =
    Line(level, text, 0, "action", emptyList(), Source.READ, inVault)

private fun key(i: Int) = SolanaPublicKey(ByteArray(32) { i.toByte() })
private fun sol(before: String, after: String) = BalanceChange(null, "SOL", BigDecimal(before), BigDecimal(after))
private fun token(i: Int, before: Int, after: Int) =
    BalanceChange(key(100 + i), "Token $i", BigDecimal(before), BigDecimal(after))

private val USDC = SolanaPublicKey.from("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
private fun usdc(before: Int, after: Int) = BalanceChange(USDC, "USDC", BigDecimal(before), BigDecimal(after))

private val payer = key(1)
private val stranger = key(2)

private fun explained(vararg instructions: TransactionInstruction): Explanation =
    TransactionExplainer.explain(LegacyTransaction.compile(payer, key(9), instructions.toList()), payer)

/** Everything leaves in the last of 51 payments, which all read as information. */
private fun dust(): Explanation {
    val small = List(50) { SystemProgram.transfer(payer, stranger, 1) }.toTypedArray()
    val read = explained(*small, SystemProgram.transfer(payer, stranger, 500_000_000_000))
    assertEquals(51, read.lines.count { it.action == "sol.send" })
    return read.copy(balances = listOf(sol("500", "0")), simulation = SimulationStatus.DONE)
}

/** A first warning, tokens nobody asked for that come in, and the approve of all the USDC as the second warning. */
private fun junkIn(): Explanation {
    val system = SolanaPublicKey(ByteArray(32))
    val advance = TransactionInstruction(
        system, listOf(AccountMeta(key(3), false, true), AccountMeta(key(4), false, false), AccountMeta(payer, true, false)),
        byteArrayOf(4, 0, 0, 0),
    )
    val approve = approveCheckedInstruction(key(5), USDC, stranger, payer, amount = 9_999_000_000uL, decimals = 6u)
    val read = explained(advance, approve)
    assertEquals(listOf("sys.nonce.advance", "approve.limited"), read.lines.map { it.action })
    assertEquals(setOf(Level.WARNING), read.lines.map { it.level }.toSet())
    return read.copy(
        balances = listOf(sol("1", "0.99")) + (1..26).map { token(it, 0, 1) }, simulation = SimulationStatus.DONE,
    )
}

/** Worthless tokens that were already there leave together with all the USDC. */
private fun junkOut(): Explanation {
    val sends = (1..26).map { line(Level.INFO, "Sends worthless token $it.", inVault = false) }
    return Explanation(
        lines = sends + line(Level.INFO, "Sends 10000 USDC.", inVault = false),
        balances = listOf(sol("1", "0.99")) + (1..26).map { token(it, 1, 0) } + usdc(10_000, 0),
        simulation = SimulationStatus.DONE,
    )
}

/** The demanding case: the most serious line is in the vault, and there is much below it. */
private val LONG = Explanation(
    lines = listOf(line(Level.DANGER, TOP, inVault = true)) +
        (1..7).map { line(Level.WARNING, "Warning number $it about what the proposal would do.", inVault = true) } +
        line(Level.WARNING, LAST_WARNING, inVault = true) +
        (1..7).map { line(Level.INFO, "Information number $it.", inVault = false) } +
        line(Level.UNCHECKED, LAST, inVault = false),
    balances = listOf(sol("1.5", "0.2")),
)

/** Nothing worse than an unknown program, which could do anything, above a long list of harmless things. */
private val NOT_CHECKED = Explanation(
    lines = listOf(line(Level.UNCHECKED, TOP, inVault = true)) +
        (1..7).map { line(Level.INFO, "Information number $it.", inVault = false) },
    balances = (1..25).map { token(it, 1, 10) } + sol("1.5", "0.2"),
)

private const val STEP = 16f
private const val STATUS_BAR = 24
private const val NAVIGATION_BAR = 48

private fun string(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

private fun ComposeTestRule.isWhole(text: String): Boolean {
    val node = onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
    return node != null && node.boundsInRoot.height >= node.size.height - 0.5f
}

/** What must hold wherever the list has been scrolled to, when its first line is [TOP]. */
private fun ComposeTestRule.assertLineOrNote(
    level: Int = R.string.explain_level_danger,
    note: Int = R.string.explain_see_above_danger,
) {
    val line = isWhole(string(level)) && isWhole(TOP)
    assertTrue(line || isWhole(string(note)), "neither the whole line nor its level")
}

/** To the item with [last], then as far as it goes: the notes that appear on the way make the list shorter. */
private fun ComposeTestRule.scrollToEnd(last: String) {
    onNode(hasScrollToNodeAction()).performScrollToNode(hasText(last))
    repeat(3) {
        onNode(hasScrollToNodeAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        waitForIdle()
    }
}

/** What the sheet must hold whatever the window, the font size and the language. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SheetLayoutTest(
    private val window: String,
    private val fontScale: Float,
    private val language: Language,
) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} x{1} {2}")
        fun cases(): List<Array<Any>> = listOf(
            "w890dp-h400dp-land-mdpi",
            "w320dp-h400dp-port-mdpi",
            "w320dp-h568dp-port-mdpi",
            "w400dp-h890dp-port-mdpi",
        ).flatMap { window ->
            listOf(1f, 2f).flatMap { scale -> Language.entries.map { arrayOf<Any>(window, scale, it) } }
        }
    }

    @get:Rule
    val compose = createComposeRule()

    /** Whether this window has room for the title. */
    private val roomy: Boolean
        get() = window.substringAfter("-h").substringBefore("dp").toInt() >= 480 * fontScale

    private fun show(explanation: Explanation) {
        // Language first: Android orders qualifiers that way.
        RuntimeEnvironment.setQualifiers("+${language.name.lowercase()}")
        RuntimeEnvironment.setQualifiers("+$window")
        RuntimeEnvironment.setFontScale(fontScale)
        val request = SheetRequest()
        request.explanation.value = explanation
        compose.setContent { ExplainSheet(request, language) {} }
        compose.waitForIdle()
    }

    private fun text(text: String) = compose.onNode(hasText(text), useUnmergedTree = true)

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }

    private fun SemanticsNodeInteraction.assertWhole() {
        assertIsDisplayed()
        val node = fetchSemanticsNode()
        assertEquals(node.size.height.toFloat(), node.boundsInRoot.height, 0.5f, "height on screen")
        assertEquals(node.size.width.toFloat(), node.boundsInRoot.width, 0.5f, "width on screen")
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
        compose.waitForIdle()
    }

    private val balance: String
        get() = string(R.string.explain_balance_change, "SOL", "1.5", "0.2")
            .let { if (language == Language.FR) it.replace('.', ',') else it }

    @Test
    fun `the most serious line shows with its level when the sheet opens`() {
        show(LONG)
        text(string(R.string.explain_level_danger)).assertWhole()
        val node = text(TOP).fetchSemanticsNode()
        val visible = node.boundsInRoot.height
        val firstLine = text(TOP).layout().getLineBottom(0)
        assertEquals(node.positionInRoot.y, node.boundsInRoot.top, 0.5f, "top of the sentence cut")
        assertTrue(visible >= firstLine - 0.5f, "visible $visible of the first line $firstLine")
    }

    /** Status bar and navigation bar, as on a phone: Robolectric has none of its own. 1 dp is 1 px here (mdpi). */
    private fun addSystemBars() {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_BAR, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAVIGATION_BAR))
            .build()
        val sheet = ShadowDialog.getLatestDialog().window!!.decorView
        compose.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(sheet, insets) }
        compose.waitForIdle()
        val cancel = text(string(R.string.explain_cancel)).fetchSemanticsNode().boundsInRoot
        assertTrue(cancel.bottom <= sheet.height - NAVIGATION_BAR, "the bars are not taken into account")
    }

    /** Where every text of the list is, on screen or not, by node. */
    private fun positions(): Map<Int, Float> = compose
        .onAllNodes(hasAnyAncestor(hasScrollToNodeAction()), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .filter { SemanticsProperties.Text in it.config }
        .associate { it.id to it.positionInRoot.y }

    /** The lines of the text of [sentence] that are whole on screen right now. */
    private fun wholeLines(sentence: String): List<Int> {
        val node = compose.onAllNodes(hasText(sentence), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
            ?: return emptyList()
        val layout = text(sentence).layout()
        val from = node.boundsInRoot.top - node.positionInRoot.y
        val to = from + node.boundsInRoot.height
        if (node.boundsInRoot.height <= 0f) return emptyList()
        return (0 until layout.lineCount).filter {
            layout.getLineTop(it) >= from - 0.5f && layout.getLineBottom(it) <= to + 0.5f
        }
    }

    /**
     * Scrolls from the top to the end by less than a line of text at a time, as a slow finger would. Every line of the
     * most serious sentence must be whole at some step, every step must move the content by as much as the finger, that
     * sentence too, and at every step, there and back, the line is whole or the note names its level.
     */
    private fun readWhileScrolling(
        level: Int = R.string.explain_level_danger,
        note: Int = R.string.explain_see_above_danger,
    ) {
        val seen = mutableSetOf<Int>()
        val moves = mutableListOf<Float>()
        val lineCount = text(TOP).layout().lineCount
        var before = positions()
        val top = text(TOP).fetchSemanticsNode().id
        while (true) {
            seen += wholeLines(TOP)
            compose.onNode(hasScrollToNodeAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, STEP) }
            compose.waitForIdle()
            compose.assertLineOrNote(level, note)
            val after = positions()
            val deltas = before.filterKeys { it in after }.mapValues { (id, y) -> y - after.getValue(id) }
            val moved = deltas.values.maxOrNull() ?: error("a jump: nothing on screen stayed")
            if (moved < 0.5f) break
            assertTrue(deltas.values.all { it <= STEP + 1.5f && it >= -0.5f }, "a jump: ${deltas.values}")
            deltas[top]?.let { assertEquals(moved, it, 1.5f, "the sentence after ${moves.size} steps") }
            moves += moved
            before = after
            assertTrue(moves.size < 1_000, "no end")
        }
        assertTrue(moves.size > 1, "nothing scrolled")
        text(END).assertIsDisplayed() // the end was reached: nothing stopped moving on the way
        assertTrue(moves.dropLast(1).all { it >= STEP - 1.5f }, "a step that moved too little: $moves")
        assertEquals((0 until lineCount).toList(), seen.sorted(), "lines of the sentence ever whole")
        if (!compose.isWhole(TOP)) assertEquals(1, text(string(note)).layout().lineCount, "the note takes more than one line")

        val list = compose.onNode(hasScrollToNodeAction())
        fun atTheTop() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() == 0f
        var steps = 0
        while (!atTheTop()) {
            compose.assertLineOrNote(level, note)
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -STEP) }
            compose.waitForIdle()
            assertTrue(++steps < 1_000, "no way back")
        }
        text(string(note)).assertDoesNotExist()
    }

    @Test
    fun `every line of the most serious sentence can be read while scrolling`() {
        show(LONG)
        readWhileScrolling()
    }

    @Test
    fun `every line of the most serious sentence can be read between the system bars`() {
        show(LONG)
        addSystemBars()
        readWhileScrolling()
    }

    @Test
    fun `a line that could not be checked does not scroll away unsaid`() {
        show(NOT_CHECKED)
        readWhileScrolling(R.string.explain_level_unchecked, R.string.explain_see_above_unchecked)
        compose.scrollToEnd(END)
        text(string(R.string.explain_see_above_unchecked)).assertWhole()
    }

    private fun change(label: String, before: String, after: String) =
        string(R.string.explain_balance_change, label, before, after)

    /** What a screen reader stops on in the list, in order: the texts of each stop, from the top to the end. */
    private fun stops(): List<List<String>> {
        val list = compose.onNode(hasScrollToNodeAction())
        val stops = LinkedHashSet<List<String>>()
        fun range() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        while (true) {
            compose.onAllNodes(hasAnyAncestor(hasScrollToNodeAction())).fetchSemanticsNodes()
                .filter { SemanticsProperties.Text in it.config }
                .sortedBy { it.positionInRoot.y }
                .forEach { node -> stops += node.config[SemanticsProperties.Text].map { it.text } }
            val before = range().value()
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 3 * STEP) }
            compose.waitForIdle()
            if (range().value() == before) return stops.toList()
        }
    }

    @Test
    fun `SOL and the known tokens come right after the most serious line, the others after the last warning`() {
        val gains = (1..3).map { token(it, 0, 9) }
        val skr = BalanceChange(SolanaPublicKey.from("SKRbvo6Gf7GondiT3BbTfuRDPqLWei4j2Qy2NPGZhW3"), "SKR", BigDecimal(1), BigDecimal(4))
        show(LONG.copy(balances = gains + skr + token(4, 5, 0) + token(5, 7, 6) + usdc(9, 8) + sol("3", "2")))
        val vault = string(R.string.explain_group_vault)
        val warning = string(R.string.explain_level_warning)
        val information = string(R.string.explain_level_info)
        val expected = listOf(
            listOf(vault, string(R.string.explain_level_danger), TOP),
            listOf(string(R.string.explain_balances)),
            listOf(change("SOL", "3", "2")),
            listOf(change("USDC", "9", "8")),
            listOf(change("SKR", "1", "4")),
            // Said again: without it, the line would seem to belong to the balances.
            listOf(vault, warning, "Warning number 1 about what the proposal would do."),
        ) + (2..7).map { listOf(warning, "Warning number $it about what the proposal would do.") } +
            listOf(
                listOf(warning, LAST_WARNING),
                listOf(string(R.string.explain_balances_others)),
                listOf(change("Token 4", "5", "0")),
                listOf(change("Token 5", "7", "6")),
            ) + (1..3).map { listOf(change("Token $it", "0", "9")) } +
            listOf(listOf(string(R.string.explain_group_wallet), string(R.string.explain_level_unchecked), LAST)) +
            (1..7).map { listOf(information, "Information number $it.") }
        assertEquals(if (roomy) listOf(listOf(string(R.string.explain_title))) + expected else expected, stops())
    }

    /**
     * [wanted] is whole when the sheet opens, and something says that there is more. The windows [tooSmall] have no room
     * for it with the largest text: there, it is one screen further at most.
     */
    private fun assertOnFirstScreen(wanted: String, vararg tooSmall: String) {
        assertTrue(compose.isWhole(string(R.string.explain_more_below)), "nothing says that there is more")
        if (fontScale == 2f && tooSmall.any { window.startsWith(it) }) {
            assertFalse(compose.isWhole(wanted), "there is room for it here")
            val list = compose.onNode(hasScrollToNodeAction())
            val screen = list.fetchSemanticsNode().size.height.toFloat()
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, screen) }
            compose.waitForIdle()
        }
        assertTrue(compose.isWhole(wanted), "not on the first screen: $wanted")
    }

    @Test
    fun `many small payments do not push the balance off the first screen`() {
        show(dust())
        assertOnFirstScreen(change("SOL", "500", "0"), "w320dp-h400dp")
    }

    @Test
    fun `tokens that come in do not push the next warning off the first screen`() {
        // Half a small screen with the largest text: the first sentence alone takes more than all of it.
        assumeFalse(window.startsWith("w320dp-h400dp") && fontScale == 2f)
        val explanation = junkIn()
        show(explanation)
        val approve = explanation.lines.single { it.action == "approve.limited" }.text
        assertTrue("9999 USDC" in approve, approve)
        assertOnFirstScreen(approve, "w890dp-h400dp", "w320dp-h568dp")
    }

    @Test
    fun `worthless tokens that leave do not push a known one off the first screen`() {
        show(junkOut())
        assertOnFirstScreen(change("USDC", "10000", "0"), "w320dp-h400dp")
    }

    @Test
    fun `everything can be reached by scrolling`() {
        show(LONG)
        for (wanted in listOf(LAST, END, balance, TOP)) {
            scrollTo(wanted)
            text(wanted).assertIsDisplayed()
        }
    }

    @Test
    fun `at the end of the list the most serious line is whole, or a note names its level`() {
        show(LONG)
        compose.scrollToEnd(END)
        compose.assertLineOrNote()
        val note = string(R.string.explain_see_above_danger)
        if (!compose.isWhole(TOP)) assertEquals(1, text(note).layout().lineCount, "the note takes more than one line")
    }

    @Test
    fun `the most serious sentence and the last warning are laid out in full`() {
        show(LONG)
        for (sentence in listOf(TOP, LAST_WARNING)) {
            scrollTo(sentence)
            val node = text(sentence)
            val layout = node.layout()
            assertEquals(Int.MAX_VALUE, layout.layoutInput.maxLines, "a line limit")
            assertFalse(layout.didOverflowHeight, "cut in height")
            assertEquals(sentence.length, layout.getLineEnd(layout.lineCount - 1), "not all there")
            assertFalse((0 until layout.lineCount).any { layout.isLineEllipsized(it) }, "an ellipsis")
            assertTrue(node.fetchSemanticsNode().size.height >= layout.multiParagraph.height - 0.5f, "squeezed")
        }
    }

    @Test
    fun `the title shows only where there is room for it`() {
        show(LONG)
        val title = text(string(R.string.explain_title))
        if (roomy) title.assertIsDisplayed() else title.assertDoesNotExist()
    }

    @Test
    fun `both buttons are fully visible with their whole text`() {
        show(LONG)
        for (label in listOf(string(R.string.explain_cancel), string(R.string.explain_continue_anyway))) {
            text(label).assertWhole()
            val layout = text(label).layout()
            // Not hasVisualOverflow: a text narrower than the room it was offered reports a false overflow in width.
            assertFalse(layout.didOverflowHeight, "\"$label\" is cut in height")
            assertEquals(label.length, layout.getLineEnd(layout.lineCount - 1), "\"$label\" is not all there")
            for (i in 0 until layout.lineCount) {
                val width = layout.getLineRight(i) - layout.getLineLeft(i)
                assertTrue(width <= layout.size.width + 0.5f, "\"$label\" is cut in width")
            }
            // A word broken in two is not a whole text either.
            for (i in 0 until layout.lineCount - 1) {
                assertTrue(label[layout.getLineEnd(i) - 1].isWhitespace(), "\"$label\" is broken inside a word")
            }
        }
    }

    @Test
    fun `something says so when there is more below, and no longer at the end`() {
        show(LONG)
        text(string(R.string.explain_more_below)).assertWhole()
        scrollTo(END)
        text(string(R.string.explain_more_below)).assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h890dp")
class SheetBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)

    @Test
    fun `the status, then the most serious line, are announced, and nothing else`() {
        val request = SheetRequest()
        compose.setContent { ExplainSheet(request, Language.EN) {} }
        val checking = compose.onNode(live, useUnmergedTree = true).assert(hasAnyDescendant(hasText(string(R.string.explain_checking))))
        val before = checking.fetchSemanticsNode().id
        request.explanation.value = LONG
        compose.waitForIdle()
        val after = compose.onNode(live, useUnmergedTree = true) // one only: onNode fails on two
            .assert(hasAnyDescendant(hasText(TOP)))
            .assert(hasAnyDescendant(hasText(string(R.string.explain_level_danger))))
        // The same node changes: a live region that only just appeared may not be announced.
        assertEquals(before, after.fetchSemanticsNode().id)
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
        compose.waitForIdle()
    }

    /** The end of what [long] makes. */
    private fun scrollToEnd() = scrollTo("Other line 30.")

    private fun showResult(explanation: Explanation) {
        val request = SheetRequest()
        request.explanation.value = explanation
        compose.setContent { ExplainSheet(request, Language.EN) {} }
        compose.waitForIdle()
    }

    private fun long(level: Level, top: String) = Explanation(
        // Enough of them to push the top line right out of the window.
        listOf(line(level, top, inVault = false)) +
            (1..30).map { line(minOf(level, Level.WARNING), "Other line $it.", inVault = false) },
        balances = listOf(sol("1", "0")),
    )

    private fun exists(text: Int) = compose.onAllNodes(hasText(string(text))).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `once the most serious line has scrolled away, a note names its level`() {
        showResult(long(Level.WARNING, "Short."))
        assertFalse(exists(R.string.explain_see_above_warning), "nothing is above yet")
        scrollToEnd()
        compose.onNode(hasText("Short."), useUnmergedTree = true).assertIsNotDisplayed()
        compose.onNode(hasText(string(R.string.explain_see_above_warning))).assertIsDisplayed()
    }

    @Test
    fun `a line taller than the list is named as soon as the list moves`() {
        val tall = "This sentence is very long. ".repeat(100)
        showResult(long(Level.DANGER, tall))
        compose.onNode(hasScrollToNodeAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 5f) }
        compose.waitForIdle()
        // Only the title has moved out: the line still starts on screen, and its end is out of sight.
        assertTrue(compose.isWhole(string(R.string.explain_level_danger)), "the start of the line")
        assertFalse(compose.isWhole(tall), "the line fits: nothing is tested")
        compose.onNode(hasText(string(R.string.explain_see_above_danger))).assertIsDisplayed()
    }

    @Test
    fun `the longest note holds on one line in a narrow window with large text`() {
        RuntimeEnvironment.setQualifiers("+fr")
        RuntimeEnvironment.setQualifiers("+w320dp-h568dp")
        RuntimeEnvironment.setFontScale(2f)
        val request = SheetRequest()
        request.explanation.value = long(Level.WARNING, "This sentence is very long. ".repeat(60))
        compose.setContent { ExplainSheet(request, Language.FR) {} }
        compose.waitForIdle()
        scrollToEnd()
        val results = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(string(R.string.explain_see_above_warning)))
            .fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        assertEquals(1, results.single().lineCount)
    }

    @Test
    fun `no note names the level of a line that is only information`() {
        showResult(long(Level.INFO, "This sentence is very long. ".repeat(60)))
        scrollToEnd()
        assertFalse(exists(R.string.explain_see_above_danger))
        assertFalse(exists(R.string.explain_see_above_warning))
        assertFalse(exists(R.string.explain_see_above_unchecked))
    }

    /** Every line of [explanation] can be scrolled to, with nothing to press first. */
    private fun assertAllThere(explanation: Explanation) {
        for (line in explanation.lines) {
            scrollTo(line.text)
            compose.onAllNodes(hasText(line.text), useUnmergedTree = true).onFirst().assertIsDisplayed()
        }
    }

    @Test
    fun `memos do not hide a payment, nor come before it`() {
        val memos = (1..5).map { MemoProgram.publishMemo(payer, "You receive 100 USDC, part $it") }
        val explanation = explained(*memos.toTypedArray(), SystemProgram.transfer(payer, stranger, 500_000_000_000))
        val payment = explanation.lines.single { it.action == "sol.send" }.text
        assertTrue("500 SOL" in payment, payment)
        showResult(explanation)
        compose.onNode(live, useUnmergedTree = true).assert(hasAnyDescendant(hasText(payment)))
        compose.onNode(hasText(payment), useUnmergedTree = true).assertIsDisplayed()
        assertAllThere(explanation)
    }

    @Test
    fun `memos and an unknown program do not push the balance off the first screen`() {
        val memos = List(60) { MemoProgram.publishMemo(payer, "gm") }
        val unknown = TransactionInstruction(key(60), listOf(AccountMeta(payer, true, true)), byteArrayOf(1))
        val read = explained(*memos.toTypedArray(), unknown)
        val loss = "sim.loss.only"
        val simulated = Line(Level.WARNING, GuardTexts.EN.t(loss), -1, loss, emptyList(), Source.SIMULATION)
        assertEquals(60, read.lines.count { it.action == "memo" })
        showResult(
            read.copy(lines = read.lines + simulated, balances = listOf(sol("500", "0")), simulation = SimulationStatus.DONE),
        )
        val program = read.lines.single { it.level == Level.UNCHECKED }.text
        for (seen in listOf(simulated.text, string(R.string.explain_balance_change, "SOL", "500", "0"), program)) {
            assertTrue(compose.isWhole(seen), seen)
        }
    }

    @Test
    fun `unknown programs do not hide that balances are missing`() {
        val programs = (1..5).map { i ->
            TransactionInstruction(
                SolanaPublicKey(ByteArray(32) { (60 + i).toByte() }), listOf(AccountMeta(payer, true, true)), byteArrayOf(1),
            )
        }
        val read = explained(*programs.toTypedArray())
        val missing = "sim.balances.incomplete"
        val explanation = read.copy(
            lines = read.lines + Line(Level.UNCHECKED, GuardTexts.EN.t(missing), -1, missing, emptyList(), Source.SIMULATION),
        )
        assertEquals(6, explanation.lines.size)
        showResult(explanation)
        assertAllThere(explanation)
    }

    /** The whole list as drawn, in a window where all of it fits: the texts of each stop, and "---" for a divider. */
    private fun drawn(): List<String> {
        assertFalse(exists(R.string.explain_more_below), "the window is too small for this test")
        val nodes = compose.onAllNodes(hasAnyAncestor(hasScrollToNodeAction())).fetchSemanticsNodes()
            .filter { SemanticsProperties.Text in it.config }
            .sortedBy { it.positionInRoot.y }
        return nodes.flatMapIndexed { i, node ->
            val gap = if (i == 0) 0f else node.positionInRoot.y - nodes[i - 1].run { positionInRoot.y + size.height }
            // Two lines are 12 dp apart. A divider makes it 25, two of them 38.
            val dividers = List(((gap - 12f) / 13f).roundToInt().coerceAtLeast(0)) { "---" }
            dividers + node.config[SemanticsProperties.Text].joinToString(" | ") { it.text }
        }
    }

    private fun showTall(explanations: List<Explanation>, check: (Explanation) -> Unit) {
        RuntimeEnvironment.setQualifiers("+w400dp-h9000dp-mdpi")
        val request = SheetRequest()
        compose.setContent { ExplainSheet(request, Language.EN) {} }
        for (explanation in explanations) {
            request.explanation.value = explanation
            compose.waitForIdle()
            check(explanation)
        }
    }

    @Test
    fun `titles and dividers are right with either block of balances, both or none`() {
        val a = line(Level.WARNING, "a", inVault = false)
        val b = line(Level.WARNING, "b", inVault = false)
        val i = line(Level.INFO, "i", inVault = false)
        fun Line.vault() = copy(text = "v$text", inVault = true)
        val known = listOf(sol("1", "0"))
        val other = listOf(token(1, 5, 0))
        val none = emptyList<BalanceChange>()

        val first = listOf("---", string(R.string.explain_balances), "SOL: 1 → 0")
        val second = listOf("---", string(R.string.explain_balances_others), "Token 1: 5 → 0")
        val alone = listOf("---", string(R.string.explain_balances), "Token 1: 5 → 0")
        val wallet = string(R.string.explain_group_wallet)
        val vault = string(R.string.explain_group_vault)
        val cases = listOf(
            (listOf(a, b, i) to known + other) to
                listOf("Warning | a") + first + "---" + "Warning | b" + second + "---" + "Information | i",
            (listOf(a, b, i) to known) to listOf("Warning | a") + first + "---" + "Warning | b" + "Information | i",
            (listOf(a, b, i) to other) to listOf("Warning | a", "Warning | b") + alone + "---" + "Information | i",
            (listOf(a, b, i) to none) to listOf("Warning | a", "Warning | b", "Information | i"),
            // Every line is serious.
            (listOf(a, b) to known + other) to listOf("Warning | a") + first + "---" + "Warning | b" + second,
            (listOf(a, b) to other) to listOf("Warning | a", "Warning | b") + alone,
            // Only the first one is, or there is only one.
            (listOf(a, i) to known + other) to listOf("Warning | a") + first + second + "---" + "Information | i",
            (listOf(a) to known + other) to listOf("Warning | a") + first + second,
            (listOf(a) to other) to listOf("Warning | a") + alone,
            (listOf(i) to known) to listOf("Information | i") + first,
            // With a vault: each line that follows balances says its group again.
            (listOf(a, a.vault(), i, i.vault()) to known + other) to listOf("$wallet | Warning | a") + first + "---" +
                "$vault | Warning | va" + second + "---" + "$wallet | Information | i" + "$vault | Information | vi",
            (listOf(a.vault(), b.vault(), i.vault()) to known + other) to listOf("$vault | Warning | va") + first + "---" +
                "$vault | Warning | vb" + second + "---" + "$vault | Information | vi",
            (listOf(a.vault(), b.vault(), i.vault()) to other) to
                listOf("$vault | Warning | va", "Warning | vb") + alone + "---" + "$vault | Information | vi",
            (listOf(a.vault(), b.vault(), i.vault()) to none) to
                listOf("$vault | Warning | va", "Warning | vb", "Information | vi"),
            (listOf(a.vault(), i.vault()) to known) to
                listOf("$vault | Warning | va") + first + "---" + "$vault | Information | vi",
        )
        val expected = cases.iterator()
        showTall(cases.map { (given, _) -> Explanation(given.first, given.second, SimulationStatus.DONE) }) {
            assertEquals(expected.next().second, drawn().drop(1)) // after the title of the sheet
            compose.onNode(live, useUnmergedTree = true).assert(hasAnyDescendant(hasText(it.lines.first().text)))
        }
    }

    @Test
    fun `every line and every balance shows exactly once`() {
        val lines = Level.entries.flatMap { level ->
            (1..6).map { line(level, "$level $it.", inVault = it % 2 == 0) }
        } + (1..3).map { line(Level.INFO, "Memo $it.", inVault = false).copy(action = "memo") }
        val changes = (1..30).map { token(it, it % 3, 1) } + usdc(1, 2) + sol("1", "0")
        val all = listOf(lines, lines.filter { it.level >= Level.WARNING }, lines.filter { it.level <= Level.UNCHECKED }, lines.take(1))
        showTall(all.flatMap { some -> listOf(changes, changes.dropLast(2), changes.takeLast(2)).map { Explanation(some, it) } }) {
            val wanted = it.lines.map { line -> line.text } + it.balances.map { change ->
                string(R.string.explain_balance_change, change.label, change.before.toPlainString(), change.after.toPlainString())
            }
            val shown = compose.onAllNodes(hasAnyAncestor(hasScrollToNodeAction()), useUnmergedTree = true).fetchSemanticsNodes()
                .flatMap { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() } }.map { text -> text.text }
            assertEquals(wanted.sorted(), shown.filter { text -> text in wanted }.sorted())
        }
    }

    @Test
    fun `scrolling away and back does not announce again`() {
        val tall = "This sentence is very long. ".repeat(60)
        showResult(long(Level.DANGER, tall))
        compose.onNode(live, useUnmergedTree = true).assert(hasAnyDescendant(hasText(tall)))
        scrollToEnd()
        scrollTo(tall)
        compose.onNode(hasText(tall), useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(live, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `continue shows as disabled for a moment, cancel does not`() {
        val request = SheetRequest()
        compose.mainClock.autoAdvance = false
        compose.setContent { ExplainSheet(request, Language.EN) {} }
        request.explanation.value = LONG
        compose.mainClock.advanceTimeBy(100)
        val continueButton = compose.onNode(hasText(string(R.string.explain_continue_anyway)))
        continueButton.assertIsNotEnabled()
        compose.onNode(hasText(string(R.string.explain_cancel))).assertIsEnabled()
        compose.mainClock.advanceTimeBy(CONTINUE_DELAY_MILLIS)
        continueButton.assertIsEnabled()
    }

    @Test
    fun `two hosts of one gate show one sheet`() {
        val gate = ExplainGate({ _, _, _ -> LONG })
        compose.setContent {
            ExplainGateHost(gate)
            ExplainGateHost(gate)
        }
        compose.waitForIdle()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val asked = scope.launch { gate.ask { LONG } }
        compose.waitForIdle()
        compose.onNode(hasText(string(R.string.explain_title))).assertExists()
        asked.cancel()
    }
}

/** How the phone is set: the window in dp and its density, the same screen in pixels each time, and the font size. */
class Display(val window: String, val fontScale: Float) {
    override fun toString() = "$window x$fontScale"
}

/**
 * The font or display size changes while the sheet is open, in an activity that handles the change itself: nothing is
 * recreated by Android, but Material throws the window of the sheet away and builds another.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SheetConfigurationTest(private val from: Display, private val to: Display, private val scrolled: Boolean) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} to {1}, scrolled: {2}")
        fun cases(): List<Array<Any>> {
            val normal = "w400dp-h890dp-port-160dpi"
            val larger = "w320dp-h712dp-port-200dpi"
            val font = Display(normal, 1f) to Display(normal, 2f)
            val density = Display(normal, 1.5f) to Display(larger, 1.5f)
            return listOf(font, density)
                .flatMap { (a, b) -> listOf(a to b, b to a) }
                .flatMap { (a, b) -> listOf(false, true).map { arrayOf(a, b, it) } }
        }
    }

    /** Without this, Robolectric recreates the activity at each change, as Android does. */
    @get:Rule(order = 0)
    val handlesChanges = object : ExternalResource() {
        override fun before() {
            val packages = RuntimeEnvironment.getApplication().packageManager
            val activity = ComponentName(RuntimeEnvironment.getApplication(), ComponentActivity::class.java)
            val info = packages.getActivityInfo(activity, 0).apply { configChanges = -1 } // all of them
            shadowOf(packages).addOrUpdateActivity(info)
        }
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun set(display: Display) {
        RuntimeEnvironment.setQualifiers("+${display.window}")
        RuntimeEnvironment.setFontScale(display.fontScale)
    }

    private fun assertSheetWorks() {
        fun assertButtons() = listOf(R.string.explain_cancel, R.string.explain_continue_anyway)
            .forEach { assertTrue(compose.isWhole(string(it)), "\"${string(it)}\" is not whole") }
        compose.assertLineOrNote()
        assertButtons()
        compose.scrollToEnd(END)
        compose.assertLineOrNote()
        assertButtons()
        compose.onNode(hasScrollToNodeAction()).performScrollToIndex(0)
        compose.waitForIdle()
        assertTrue(compose.isWhole(string(R.string.explain_level_danger)) && compose.isWhole(TOP), "the line at the top")
        assertTrue(compose.isWhole(string(R.string.explain_more_below)), "the note at the top")
        assertButtons()
        compose.mainClock.advanceTimeBy(CONTINUE_DELAY_MILLIS)
        compose.onNode(hasText(string(R.string.explain_continue_anyway))).assertIsEnabled()
    }

    @Test
    fun `the sheet goes on after the change, and after the change back`() {
        set(from)
        val request = SheetRequest()
        request.explanation.value = LONG
        compose.setContent { ExplainSheet(request, Language.EN) {} }
        compose.waitForIdle()
        for (display in listOf(to, from)) {
            if (scrolled) compose.scrollToEnd(END)
            val activity = compose.activity
            val sheet = ShadowDialog.getLatestDialog()
            set(display)
            compose.waitForIdle()
            assertSame(activity, compose.activity, "the activity was recreated")
            assertNotSame(sheet, ShadowDialog.getLatestDialog(), "the window was not built again: nothing is tested")
            assertSheetWorks()
        }
    }
}
