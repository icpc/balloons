package org.icpclive.balloons.inflation

import kotlinx.coroutines.runBlocking
import org.icpclive.balloons.TestDatabase
import org.icpclive.balloons.event.Balloon
import org.icpclive.balloons.event.Contest
import org.icpclive.balloons.event.Problem
import org.icpclive.balloons.event.State
import org.icpclive.balloons.event.Team
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class InflationPaletteTest {
    @TempDir
    lateinit var directory: Path

    private val palette = InflationPalette.load()

    // Contest RGB -> physical stock RGB. Keep these expectations independent of inflation-colors.json.
    private val expected =
        mapOf(
            "#1E00FE" to "#1f51c6",
            "#EBD1DC" to "#e78ea5",
            "#FF9A00" to "#ff6624",
            "#9A00FF" to "#714d9e",
            "#FEFF01" to "#f2df3c",
            "#F2C230" to "#c19a3b",
            "#FF01FF" to "#c62b6d",
            "#FE0000" to "#94161b",
            "#000000" to "#2b2b2b",
            "#00FF01" to "#2cb13b",
            "#39751F" to "#228b22",
            "#01FFFF" to "#5ca3e4",
            "#FFFFFF" to "#f3ebd7",
            "#44BDC6" to "#00a3a1",
            "#731A46" to "#5a3a54",
        )

    private fun contest(colors: List<String?>): State {
        val team = Team("spb1", "1", "Team", "spb")
        val problems = colors.mapIndexed { i, color -> Problem("p$i", "p$i", "p$i", color) }
        val balloons = problems.mapIndexed { i, problem -> Balloon("r$i", false, team.id, problem.id, i.seconds) }
        return State(Contest("test", listOf(team), problems), balloons.associateBy { it.runId })
    }

    @Test
    fun `all fifteen contest colors use physical stock in the queue and delivery`() =
        runBlocking {
            val repository = TestDatabase(directory).module.inflationRepository
            val state = contest(expected.keys.map { it + "FF" } + expected.values)
            assertEquals(expected.values.toSet(), palette.colors.keys)
            for ((alias, physical) in expected) {
                assertEquals(physical, palette.key(alias))
                val stock = InflationCommand("stock", color = alias, quantity = 2, expected = 0)
                repository.apply("first", stock, palette) { state }
            }
            val view = repository.apply("second", InflationCommand("sync"), palette) { state }
            assertEquals(15, view.colors.size)
            assertEquals(0, view.unassigned)
            assertTrue(view.colors.all { it.stock == 2 && it.remaining == 0 })
            val delivery = repository.deliveryStock(state, palette)
            assertEquals(expected.values.associateWith { 2L }, delivery.free)
            assertEquals(expected.values + expected.values, delivery.problemColors.values.toList())
            assertEquals("Красные", palette.label(palette.key("#FF0000FF")!!).ru)
        }

    @Test
    fun `unknown shades keep separate stock and visible hex without borrowing a nearby label`() =
        runBlocking {
            val repository = TestDatabase(directory).module.inflationRepository
            val state = contest(listOf("#FE0001ff", "#FE0000", "#FF0000", "#invalid", null))
            val stock = InflationCommand("stock", color = "#94161B", quantity = 3, expected = 0)
            val view = repository.apply("first", stock, palette) { state }
            assertEquals(2, view.unassigned)
            assertEquals(16, view.colors.size)
            val unknown = view.colors.single { it.remaining > 0 }
            assertEquals("#fe0001", unknown.color)
            assertEquals("Вне палитры · #fe0001", unknown.ru)
            assertEquals("Not in palette · #fe0001", unknown.en)
            assertEquals(1, unknown.remaining)
            val delivery = repository.deliveryStock(state, palette)
            assertEquals(0L, delivery.free["#fe0001"])
            assertEquals(3L, delivery.free["#94161b"])
            assertNull(delivery.problemColors["p3"])
        }

    @Test
    fun `a local palette replaces the bundle and rejects ambiguous or malformed aliases`() {
        val path = directory.resolve("inflation-colors.json")
        path.writeText("""[{"hex":"#ABCDEF","cameraName":"custom","ru":"Свой","en":"Custom","aliases":["#FE0000"]}]""")
        val custom = InflationPalette.load(path)
        assertEquals(setOf("#abcdef"), custom.colors.keys)
        assertEquals("#abcdef", custom.key("#fe0000ff"))
        assertEquals("#ff0000", custom.key("#FF0000"))
        val entry = custom.colors.values.single()
        val other = entry.copy(hex = "#fedcba", aliases = listOf("#fe0000FF"))
        assertFailsWith<IllegalArgumentException> { InflationPalette(listOf(entry, other)) }
        assertFailsWith<IllegalArgumentException> { InflationPalette(listOf(entry.copy(aliases = listOf("#invalid")))) }
    }
}
