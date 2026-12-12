package com.obdl.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random

class GearMeasureTest {
    private val truth = doubleArrayOf(7.4, 13.6, 20.3, 27.9, 34.5)

    /** A drive through every gear: steady stretches at several rpm, with clutch-in shifts and noise between them. */
    private fun drive(seed: Long, rounds: Int = 3): GearMeasure.Track {
        val rnd = Random(seed)
        val t = ArrayList<Double>(); val isRpm = ArrayList<Boolean>(); val v = ArrayList<Double>()
        var now = 0.0
        fun sample(speed: Double, rpm: Double) {
            // OBD speed is whole km/h; rpm wobbles a little
            t.add(now); isRpm.add(false); v.add(Math.round(speed).toDouble())
            t.add(now + 0.1); isRpm.add(true); v.add(rpm + rnd.nextGaussian() * 15)
            now += 0.25
        }
        repeat(rounds) {
            for (g in truth) {
                // pull through the gear: rpm rises steadily, speed follows the gear
                val from = 1300.0 + rnd.nextDouble() * 500; val to = from + 1200 + rnd.nextDouble() * 800
                val steps = 60 + rnd.nextInt(40)
                for (k in 0 until steps) { val rpm = from + (to - from) * k / steps; sample(rpm * g / 1000, rpm) }
                // clutch in: revs fall to idle while the car rolls on
                val speed = to * g / 1000
                for (k in 0 until 8) sample(speed - k * 0.3, 900.0 + rnd.nextDouble() * 1400)
            }
            // random junk: wheelspin and coasting
            for (k in 0 until 20) sample(15 + rnd.nextDouble() * 60, 1200 + rnd.nextDouble() * 3000)
        }
        return GearMeasure.Track(t.toDoubleArray(), isRpm.toBooleanArray(), v.toDoubleArray())
    }

    @Test fun findsFiveGearsThroughNoiseAndClutch() {
        val r = GearMeasure.measure(listOf(drive(1), drive(2), drive(3)))
        assertEquals(r.text(), 5, r.gears.size)
        assertEquals(3, r.drives)
        for (i in truth.indices) assertEquals("gear ${i + 1} in ${r.text()}", truth[i], r.gears[i].kmhPer1000, 0.4)
        assertTrue(r.gears.all { it.samples > 0 })
    }

    @Test fun tooLittleDrivingFindsNothing() {
        val short = drive(4, rounds = 1).let { d ->
            val n = 30  // a few seconds only
            GearMeasure.Track(d.time.copyOf(n), d.isRpm.copyOf(n), d.value.copyOf(n))
        }
        val r = GearMeasure.measure(listOf(short))
        assertTrue(r.gears.isEmpty())
        assertTrue(GearMeasure.measure(emptyList()).gears.isEmpty())
    }

    @Test fun slowAndLowRevsAreIgnored() {
        // crawling in traffic: under 12 km/h, or under 1100 rpm
        val t = ArrayList<Double>(); val isRpm = ArrayList<Boolean>(); val v = ArrayList<Double>()
        for (k in 0 until 400) { t.add(k * 0.5); isRpm.add(k % 2 == 1); v.add(if (k % 2 == 1) 1500.0 else 10.0) }
        for (k in 400 until 800) { t.add(k * 0.5); isRpm.add(k % 2 == 1); v.add(if (k % 2 == 1) 1000.0 else 30.0) }
        val r = GearMeasure.measure(listOf(GearMeasure.Track(t.toDoubleArray(), isRpm.toBooleanArray(), v.toDoubleArray())))
        assertEquals(0, r.drives)
        assertTrue(r.gears.isEmpty())
    }

    @Test fun readsRecordedCsvFiles() {
        val dir = File(System.getProperty("java.io.tmpdir"), "gear-measure-test-" + System.nanoTime()).apply { mkdirs() }
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        val start = 1_700_000_000_000L
        val files = (1L..2L).map { seed ->
            val d = drive(seed)
            File(dir, "drive-2026010$seed-120000.csv").apply {
                bufferedWriter().use { w ->
                    w.write("time,channel,value\n")
                    for (i in d.time.indices) {
                        val ts = iso.format(Date(start + (d.time[i] * 1000).toLong()))
                        w.write("$ts,${if (d.isRpm[i]) "rpm" else "speed"},${d.value[i]}\n")
                    }
                    w.write("${iso.format(Date(start))},coolant,85\n")
                }
            }
        }
        val bad = File(dir, "drive-broken.csv").apply { writeText("not a recording\n") }
        val r = GearMeasure.measureFiles(files + bad)
        assertEquals(2, r.drives)
        assertEquals(r.text(), 5, r.gears.size)
        files.forEach { it.delete() }; bad.delete(); dir.delete()
    }
}
