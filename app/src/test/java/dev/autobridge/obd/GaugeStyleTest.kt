package dev.autobridge.obd

import org.junit.Assert.assertEquals
import org.junit.Test

class GaugeStyleTest {
    @Test fun aStyleRoundTrips() {
        val style = GaugeStyle(DialStyle.NEEDLE, TileStyle.STRIPE, ColorMode.ACCENT, TextSize.LARGE)
        assertEquals(style, GaugeStyle.decode(style.encode()))
        assertEquals(GaugeStyle.DEFAULT, GaugeStyle.decode(GaugeStyle.DEFAULT.encode()))
    }

    @Test fun nothingOrGarbageIsTheDefault() {
        assertEquals(GaugeStyle.DEFAULT, GaugeStyle.decode(null))
        assertEquals(GaugeStyle.DEFAULT, GaugeStyle.decode(""))
        assertEquals(GaugeStyle.DEFAULT, GaugeStyle.decode("x,y,z,w"))
    }

    @Test fun eachPartFallsBackOnItsOwn() {
        val style = GaugeStyle.decode("DIGITAL,NOPE,MONO")
        assertEquals(DialStyle.DIGITAL, style.dial)
        assertEquals(TileStyle.BAR, style.tile)
        assertEquals(ColorMode.MONO, style.color)
        assertEquals(TextSize.NORMAL, style.size)
    }

    @Test fun largerTextIsLarger() {
        assertEquals(true, TextSize.SMALL.scale < TextSize.NORMAL.scale && TextSize.NORMAL.scale < TextSize.LARGE.scale)
    }

    @Test fun theCarButtonGoesThroughEveryDialAndKeepsColourAndSize() {
        var style = GaugeStyle(color = ColorMode.MONO, size = TextSize.LARGE)
        val seen = DialStyle.entries.map { style = style.next(); style }
        assertEquals(DialStyle.entries.toSet(), seen.map { it.dial }.toSet())
        assertEquals(TileStyle.entries.toSet(), seen.map { it.tile }.toSet())
        assertEquals(setOf(ColorMode.MONO to TextSize.LARGE), seen.map { it.color to it.size }.toSet())
        assertEquals(DialStyle.ARC, style.dial)
    }

    @Test fun steppingBackUndoesSteppingForwardAndGoesRound() {
        var style = GaugeStyle.DEFAULT
        repeat(DialStyle.entries.size) {
            assertEquals(style, style.next().stepped(-1).let { back -> style.copy(dial = back.dial) })
            style = style.next()
        }
        assertEquals(DialStyle.entries.last(), GaugeStyle.DEFAULT.stepped(-1).dial)
    }

    @Test fun aClassicScaleCountsInRoundNumbers() {
        fun numbers(min: Float, max: Float) = GaugeScale.of(min, max).ticks.filter { it.major }.map { it.text }
        assertEquals(listOf("0", "1", "2", "3", "4", "5", "6"), numbers(0f, 6000f))
        assertEquals(listOf("0", "50", "100", "150", "200"), numbers(0f, 220f))
        assertEquals(listOf("10", "11", "12", "13", "14", "15", "16"), numbers(10f, 16f))
        assertEquals(emptyList<String>(), numbers(5f, 5f))
    }

    @Test fun litBlocksFollowTheReading() {
        assertEquals(0, GaugeScale.lit(null, 14))
        assertEquals(0, GaugeScale.lit(0f, 14))
        assertEquals(1, GaugeScale.lit(0.001f, 14))
        assertEquals(7, GaugeScale.lit(0.5f, 14))
        assertEquals(14, GaugeScale.lit(1f, 14))
    }
}
