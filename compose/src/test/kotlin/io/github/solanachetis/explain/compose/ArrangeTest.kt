package io.github.solanachetis.explain.compose

import io.github.solanachetis.explain.Level
import io.github.solanachetis.explain.Line
import io.github.solanachetis.explain.Source
import kotlin.test.Test
import kotlin.test.assertEquals

class ArrangeTest {
    private fun line(level: Level, name: String, inVault: Boolean = false, action: String = "action") =
        Line(level, name, 0, action, emptyList(), Source.READ, inVault)

    private fun memo(name: String, inVault: Boolean = false) = line(Level.INFO, name, inVault, "memo")

    private fun names(lines: List<Line>) = arrange(lines).map { it.text }

    @Test
    fun `most serious first, reading order kept within a level`() {
        val lines = listOf(
            line(Level.INFO, "i1"), line(Level.WARNING, "w1"), line(Level.DANGER, "d1"),
            line(Level.UNCHECKED, "u1"), line(Level.WARNING, "w2"), line(Level.DANGER, "d2"),
        )
        assertEquals(listOf("d1", "d2", "w1", "w2", "u1", "i1"), names(lines))
    }

    @Test
    fun `no line is ever left out`() {
        val lines = Level.entries.flatMap { level -> (1..125).map { line(level, "$level $it", inVault = it % 2 == 0) } }
        assertEquals(lines.map { it.text }.toSet(), names(lines).toSet())
        assertEquals(500, names(lines).size)
    }

    @Test
    fun `memos come last, whoever they are about`() {
        val lines = listOf(
            memo("m1"), memo("vm", inVault = true), line(Level.INFO, "vi", inVault = true), memo("m2"), line(Level.INFO, "i"),
        )
        assertEquals(listOf("i", "vi", "m1", "m2", "vm"), names(lines))
        assertEquals(listOf("m1", "m2"), names(listOf(memo("m1"), memo("m2"))))
    }

    @Test
    fun `a level counts before the group, so vault lines cannot bury a line about the wallet`() {
        val lines = listOf(line(Level.DANGER, "vd", inVault = true)) +
            (1..100).map { line(Level.WARNING, "vw$it", inVault = true) } +
            (1..5).map { line(Level.INFO, "vi$it", inVault = true) } +
            line(Level.UNCHECKED, "u") + line(Level.WARNING, "w")
        assertEquals(listOf("vd", "w", "vw1"), names(lines).take(3))
        assertEquals(listOf("vw100", "u", "vi1", "vi2", "vi3", "vi4", "vi5"), names(lines).drop(101))
    }

    @Test
    fun `within a level the wallet comes before the vault`() {
        val lines = listOf(
            line(Level.WARNING, "v1", inVault = true), line(Level.WARNING, "w1"),
            line(Level.WARNING, "v2", inVault = true), line(Level.WARNING, "w2"),
        )
        assertEquals(listOf("w1", "w2", "v1", "v2"), names(lines))
    }
}
