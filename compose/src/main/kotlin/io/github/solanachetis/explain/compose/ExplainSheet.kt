package io.github.solanachetis.explain.compose

import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.solanachetis.explain.BalanceChange
import io.github.solanachetis.explain.Explanation
import io.github.solanachetis.explain.Language
import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.Line
import io.github.solanachetis.explain.SimulationStatus
import io.github.solanachetis.explain.guard.KnownTokens
import java.math.BigDecimal
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * From this window height up, at font scale 1 and that much more with larger text, there is room for the drag handle
 * and the title. Below it, the sheet starts with the most serious line.
 */
private val ROOM = 480.dp

/**
 * All the [lines], in the order to show them: most serious first, whatever the group. Within a level, memos come last:
 * their text is written by whoever made the transaction, so they never come before what it does. Then the wallet comes
 * before the vault, then the reading order is kept. So the vault lines, written by whoever made the proposal, can never
 * push a line about the wallet below a less serious one.
 */
internal fun arrange(lines: List<Line>): List<Line> =
    lines.sortedWith(compareByDescending<Line> { it.level }.thenBy { it.action == "memo" }.thenBy { it.inVault })

/**
 * All the [balances], in the two blocks to show: SOL then the [KnownTokens], and the other tokens. In each, the tokens
 * that go down come before those that come in.
 *
 * Whoever makes the transaction chooses how many tokens move, but cannot add a row to the first block: it has one for
 * SOL and one for each known token at most. The second can be of any length, and there worthless tokens that leave can
 * come before one that matters.
 */
private fun arrangeBalances(balances: List<BalanceChange>): Pair<List<BalanceChange>, List<BalanceChange>> =
    balances.sortedWith(compareBy<BalanceChange> { it.mint != null }.thenBy { it.after >= it.before })
        .partition { change -> change.mint?.let { KnownTokens.symbol(it) != null } ?: true }

/**
 * Shows the sheet of [gate] while a request is pending. Place it **once**, anywhere in the screen that calls
 * [ExplainGate.signAndSend], and keep it there: without it no sheet can show, and the request fails after a few
 * seconds. It takes no room in your layout.
 */
@Composable
public fun ExplainGateHost(gate: ExplainGate) {
    val owner: Any = LocalActivity.current ?: LocalContext.current
    // Taken from our own resources, so that the sentences are in the language of the buttons.
    val language = Language.fromTag(stringResource(R.string.explain_language))
    val host = remember(gate, owner, language) { HostToken(owner, language) }
    DisposableEffect(gate, host) {
        gate.attach(host)
        onDispose { gate.detach(host) }
    }
    val hosts by gate.hosts.collectAsState()
    val request by gate.request.collectAsState()
    val shown = request ?: return
    if (showsSheet(hosts, host)) {
        key(shown) { ExplainSheet(shown, language) { proceed -> gate.choose(shown, proceed) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExplainSheet(request: SheetRequest, language: Language, onChoose: (Boolean) -> Unit) {
    val explanation by request.explanation.collectAsState()
    val title = stringResource(R.string.explain_title)
    // Read here: this is the app's window, not the one of the sheet.
    val window = LocalWindowInfo.current.containerSize
    val roomy = with(LocalDensity.current) { window.height.toDp() >= ROOM * fontScale }
    ModalBottomSheet(
        onDismissRequest = { onChoose(false) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = if (roomy) {
            { BottomSheetDefaults.DragHandle() }
        } else {
            null
        },
    ) {
        // Everything above the buttons scrolls, the most serious line too; the notes say what is out of sight.
        Column(
            modifier = Modifier.fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = if (roomy) 0.dp else 12.dp, bottom = 12.dp)
                .semantics { paneTitle = title },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val list = rememberLazyListState()
            Findings(explanation, language, title.takeIf { roomy }, list, Modifier.weight(1f, fill = false))
            Notes(explanation?.verdict, list)
            Buttons(explanation, onChoose)
        }
    }
}

/**
 * The part above the buttons, which scrolls. It starts with the status, "Checking…" then the most serious line, which
 * screen readers announce; the rest they read when asked.
 *
 * Then come SOL and the known tokens, before the other lines: whoever made the transaction can put any number of small
 * payments before a big one, but not before what they add up to. The other tokens, of which there can be any number too,
 * come after the last warning, and before the lines that are no warning.
 */
@Composable
private fun Findings(
    explanation: Explanation?,
    language: Language,
    title: String?,
    list: LazyListState,
    modifier: Modifier,
) {
    val lines = remember(explanation) { arrange(explanation?.lines.orEmpty()) }
    val grouped = lines.any { it.inVault }
    val top = lines.firstOrNull()
    // Scrolled once, the line may leave the screen and come back: it must not be announced again then.
    var announced by remember { mutableStateOf(false) }
    LaunchedEffect(explanation) {
        if (explanation != null) {
            snapshotFlow { list.canScrollBackward }.first { it }
            announced = true
        }
    }

    LazyColumn(modifier.fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (title != null) {
            item(key = "title") {
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            }
        }
        // One item and one node from start to end: a live region that only just appeared may not be announced.
        item(key = "status") {
            val live = if (announced) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.then(live)) {
                if (explanation == null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                        Text(stringResource(R.string.explain_checking))
                    }
                } else if (top != null) {
                    if (grouped) GroupTitle(top.inVault)
                    LineRow(top)
                }
            }
        }
        if (explanation == null) return@LazyColumn
        if (explanation.simulation == SimulationStatus.UNAVAILABLE) {
            item { Text(stringResource(R.string.explain_simulation_unavailable)) }
        }
        val (main, others) = arrangeBalances(explanation.balances)
        val (serious, quiet) = lines.drop(1).partition { it.level >= Level.WARNING }
        // The line right above what comes next, or null if balances are.
        var above = top
        if (main.isNotEmpty()) {
            item { Balances(R.string.explain_balances, main, language) }
            above = null
        }
        lineItems(serious, above, grouped)
        above = serious.lastOrNull() ?: above
        if (others.isNotEmpty()) {
            val title = if (main.isEmpty()) R.string.explain_balances else R.string.explain_balances_others
            item { Balances(title, others, language) }
            above = null
        }
        lineItems(quiet, above, grouped)
    }
}

/**
 * One item for each of [lines]. [above] is the line right above them, or null if balances are: these have a title of
 * their own, so a divider ends them and the group is said again.
 */
private fun LazyListScope.lineItems(lines: List<Line>, above: Line?, grouped: Boolean) {
    if (lines.isNotEmpty() && above == null) item { HorizontalDivider() }
    itemsIndexed(lines) { index, line ->
        val previous = if (index > 0) lines[index - 1] else above
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            if (grouped && previous?.inVault != line.inVault) GroupTitle(line.inVault)
            LineRow(line)
        }
    }
}

/**
 * Above the buttons, what is out of sight: the most serious line, by its level, once the list has moved away from it,
 * and that there is more below.
 */
@Composable
private fun Notes(verdict: Level?, list: LazyListState) {
    val lineAbove by remember(list) {
        derivedStateOf {
            val line = list.layoutInfo.visibleItemsInfo.find { it.key == "status" }
            // Before any scrolling it starts at the top: if it is cut then, it is below, not above.
            list.canScrollBackward &&
                (line == null || line.offset < 0 || line.offset + line.size > list.layoutInfo.viewportEndOffset)
        }
    }
    val above = verdict.takeIf { lineAbove && it != null && it >= Level.UNCHECKED }
    val below = list.canScrollForward
    if (above == null && !below) return
    Column {
        HorizontalDivider()
        if (above != null) {
            val note = when (above) {
                Level.DANGER -> R.string.explain_see_above_danger
                Level.WARNING -> R.string.explain_see_above_warning
                else -> R.string.explain_see_above_unchecked
            }
            Note(stringResource(note), levelColor(above))
        }
        if (below) Note(stringResource(R.string.explain_more_below), Color.Unspecified)
    }
}

@Composable
private fun Note(text: String, color: Color) {
    Text(
        text,
        color = color,
        // Small and tight, to stay on one line in a narrow window with large text.
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun GroupTitle(inVault: Boolean) {
    Text(
        stringResource(if (inVault) R.string.explain_group_vault else R.string.explain_group_wallet),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(bottom = 4.dp).semantics { heading() },
    )
}

/** The level in words and colour, then the sentence exactly as it came: plain text, however long. */
@Composable
private fun LineRow(line: Line) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            stringResource(levelName(line.level)),
            color = levelColor(line.level),
            style = MaterialTheme.typography.labelLarge,
        )
        Text(line.text, style = MaterialTheme.typography.bodyMedium)
    }
}

@StringRes
private fun levelName(level: Level): Int = when (level) {
    Level.DANGER -> R.string.explain_level_danger
    Level.WARNING -> R.string.explain_level_warning
    Level.UNCHECKED -> R.string.explain_level_unchecked
    Level.INFO -> R.string.explain_level_info
}

// Dark shades on a light sheet, light shades on a dark one. No green: nothing here says that all is well.
@Composable
private fun levelColor(level: Level): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return when (level) {
        Level.DANGER -> if (dark) Color(0xFFFFB4AB) else Color(0xFFA50E0E)
        Level.WARNING -> if (dark) Color(0xFFFFB870) else Color(0xFF844000)
        Level.UNCHECKED -> if (dark) Color(0xFFD0BCFF) else Color(0xFF5B3F99)
        Level.INFO -> if (dark) Color(0xFFA8C8FF) else Color(0xFF0B57A4)
    }
}

@Composable
private fun Balances(@StringRes title: Int, balances: List<BalanceChange>, language: Language) {
    fun amount(value: BigDecimal): String {
        val plain = value.stripTrailingZeros().toPlainString()
        return if (language == Language.FR) plain.replace('.', ',') else plain
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider()
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 8.dp).semantics { heading() },
        )
        for (change in balances) {
            Text(stringResource(R.string.explain_balance_change, change.label, amount(change.before), amount(change.after)))
        }
    }
}

/**
 * Cancel is there from the start. Continue appears once there is something to have read, and stays off for a moment:
 * see [CONTINUE_DELAY_MILLIS]. The gate refuses it during that moment too.
 */
@Composable
private fun Buttons(explanation: Explanation?, onChoose: (Boolean) -> Unit) {
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(explanation) {
        if (explanation != null) {
            delay(CONTINUE_DELAY_MILLIS)
            ready = true
        }
    }
    ButtonPair {
        OutlinedButton(onClick = { onChoose(false) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.explain_cancel), textAlign = TextAlign.Center)
        }
        if (explanation != null) {
            val danger = explanation.verdict == Level.DANGER
            Button(
                onClick = { onChoose(true) },
                enabled = ready,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = if (danger) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(
                    stringResource(if (danger) R.string.explain_continue_anyway else R.string.explain_continue),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * Side by side, Cancel first, when each text fits on one line in half the width. Otherwise stacked over the full width,
 * with Cancel at the bottom, where it was while it was alone.
 */
@Composable
private fun ButtonPair(content: @Composable () -> Unit) {
    Layout(content, Modifier.fillMaxWidth()) { buttons, constraints ->
        val gap = 8.dp.roundToPx()
        val width = constraints.maxWidth
        val half = (width - gap) / 2
        val sideBySide = buttons.all { it.maxIntrinsicWidth(Constraints.Infinity) <= half }
        val each = Constraints.fixedWidth(if (sideBySide) half else width)
        val placeables = buttons.map { it.measure(each) }
        val height = if (sideBySide) {
            placeables.maxOf { it.height }
        } else {
            placeables.sumOf { it.height } + gap * (placeables.size - 1)
        }
        layout(width, height) {
            if (sideBySide) {
                placeables.forEachIndexed { i, button -> button.placeRelative(i * (half + gap), (height - button.height) / 2) }
            } else {
                var y = height
                for (button in placeables) {
                    y -= button.height
                    button.placeRelative(0, y)
                    y -= gap
                }
            }
        }
    }
}
