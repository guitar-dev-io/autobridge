package dev.autobridge.obd

import dev.autobridge.obd.profile.BuiltInProfiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VehicleTest {
    private val catalog = VehicleCatalog.parse(
        listOf("src/main/assets/obd/vehicles.txt", "app/src/main/assets/obd/vehicles.txt").map(::File).first { it.exists() }.readText()
    )

    @After fun reset() {
        GaugeCatalog.redline = null
        GaugeCatalog.profile = BuiltInProfiles.findResolved(BuiltInProfiles.GENERIC_ID)!!
    }

    @Test fun theStepsNarrowDownToAnEngine() {
        assertEquals(87, catalog.makes.size)
        assertTrue(2010 in catalog.years("Ford"))
        assertTrue("Ranger" in catalog.models("Ford", 2010))
        assertTrue("Puma" !in catalog.models("Ford", 2010))
        val engines = catalog.engines("Ford", 2010, "Ranger")
        assertTrue("2.5 diesel" in engines && "3.0 diesel" in engines)
        assertTrue("an engine from later years", "2.2 diesel" !in engines)
        for (car in listOf("Isuzu" to "D-Max", "Toyota" to "Fortuner")) assertTrue(car.second in catalog.models(car.first, 2006))
    }

    @Test fun everyMakeAndYearLeadsSomewhereAndAnUnlistedMakeStillHasYears() {
        for (make in catalog.makes) assertTrue(make, catalog.years(make).any { catalog.models(make, it).isNotEmpty() })
        assertTrue(catalog.years("Wuling").isNotEmpty())
        assertTrue(catalog.models("Wuling", 2023).isEmpty())
        assertTrue(catalog.engines("Ford", 2010, "Typed in").isEmpty())
    }

    @Test fun aSavedCarComesBack() {
        for (car in listOf(Vehicle("Ford", 2010, "Ranger", "3.0 diesel"), Vehicle("Citroën"), Vehicle("MG", 2020, "ZS"))) {
            assertEquals(car, Vehicle.decode(car.encode()))
        }
        for (text in listOf(null, "", "\n2010")) assertNull(Vehicle.decode(text))
    }

    @Test fun aRangerGetsItsOwnGaugesAndOtherCarsTheGenericOnes() {
        fun id(make: String, year: Int?, model: String?) = BuiltInProfiles.idFor(Vehicle(make, year, model))
        assertEquals("ford_ranger_pjpk", id("Ford", 2010, "Ranger"))
        assertEquals("ford_ranger_px", id("Ford", 2015, "Ranger"))
        assertEquals("ford_ranger_next_gen", id("Ford", 2024, "Ranger"))
        for (car in listOf(id("Ford", 2005, "Ranger"), id("Ford", null, "Ranger"), id("Ford", 2018, "Everest"), id("Toyota", 2015, "Hilux"))) {
            assertEquals(BuiltInProfiles.GENERIC_ID, car)
        }
    }

    @Test fun aGaugeSetPickedByHandStaysUntilTheSuitableSetChanges() {
        val ranger = Vehicle("Ford", 2015, "Ranger")
        val nextGen = "ford_ranger_next_gen"
        val generic = BuiltInProfiles.GENERIC_ID
        assertEquals("another engine", nextGen, GaugeCar.profileAfter(ranger, ranger.copy(engine = "3.2 diesel"), nextGen))
        assertEquals("another year of the same set", nextGen, GaugeCar.profileAfter(ranger, ranger.copy(year = 2018), nextGen))
        assertEquals("ford_ranger_pjpk", GaugeCar.profileAfter(ranger, ranger.copy(year = 2010), nextGen))
        assertEquals(generic, GaugeCar.profileAfter(ranger, null, nextGen))
        assertEquals("ford_ranger_px", GaugeCar.profileAfter(null, ranger, generic))
        assertEquals("both cars take the generic set", nextGen, GaugeCar.profileAfter(null, Vehicle("Toyota", 2020, "Hilux"), nextGen))
    }

    @Test fun theYearsInARangerSetsNameAreTheYearsItIsUsedFor() {
        for (profile in BuiltInProfiles.all.filter { it.make == "Ford" }) {
            val from = profile.years.substringBefore('-').toInt()
            val to = profile.years.substringAfter('-').toIntOrNull()
            assertTrue(profile.name, profile.name.contains(if (to == null) "($from+)" else "($from-$to)"))
            for (year in from..(to ?: (from + 5))) {
                assertEquals("$year", profile.id, BuiltInProfiles.idFor(Vehicle("Ford", year, "Ranger")))
            }
        }
    }

    @Test fun anAnswerKeepsTheLaterStepsOnlyWhenItIsTheSame() {
        val car = Vehicle("Ford", 2015, "Ranger", "3.2 diesel")
        assertEquals(car, VehiclePicker.withMake(car, "Ford"))
        assertEquals(Vehicle("Toyota"), VehiclePicker.withMake(car, "Toyota"))
        assertEquals(car, VehiclePicker.withYear(car, 2015))
        assertEquals(Vehicle("Ford", 2016), VehiclePicker.withYear(car, 2016))
        assertEquals(car, VehiclePicker.withModel(car, "Ranger"))
        assertEquals(Vehicle("Ford", 2015, "Everest"), VehiclePicker.withModel(car, "Everest"))
        assertNull(VehiclePicker.leftOpen(car, VehiclePicker.Step.MAKE))
        assertEquals(Vehicle("Ford"), VehiclePicker.leftOpen(car, VehiclePicker.Step.YEAR))
        assertEquals(Vehicle("Ford", 2015), VehiclePicker.leftOpen(car, VehiclePicker.Step.MODEL))
        assertEquals(Vehicle("Ford", 2015, "Ranger"), VehiclePicker.leftOpen(car, VehiclePicker.Step.ENGINE))
    }

    @Test fun searchIgnoresCaseAccentsAndPunctuation() {
        val options = listOf("Citroën", "D-Max", "Ford", "GWM / Great Wall", "Ranger", "Ranger Raptor")
        assertEquals(listOf("Citroën"), VehiclePicker.search(options, "citroen"))
        assertEquals(listOf("D-Max"), VehiclePicker.search(options, " dmax "))
        assertEquals(listOf("GWM / Great Wall"), VehiclePicker.search(options, "wall great"))
        assertEquals(listOf("Ranger", "Ranger Raptor"), VehiclePicker.search(options, "RANG"))
        assertEquals(options, VehiclePicker.search(options, "  "))
        assertTrue(VehiclePicker.search(options, "zzz").isEmpty())
        assertEquals(listOf("2022", "2021"), VehiclePicker.search(listOf("2022", "2021", "2012"), "202"))
    }

    @Test fun theChosenEngineSetsTheRevDialOnTheGenericProfileOnly() {
        assertEquals(5500f, GaugeSpec.of(Gauge.RPM).zones!!.cautionMax, 0f)
        GaugeCatalog.redline = catalog.redline(Vehicle("Honda", 2003, "Civic", "2.0 Type R"))
        val spec = GaugeSpec.of(Gauge.RPM)
        assertEquals(9000f, spec.max, 0f)
        assertEquals(Zone.NORMAL, spec.zone(7000f))
        assertEquals(Zone.DANGER, spec.zone(8100f))
        GaugeCatalog.profile = BuiltInProfiles.findResolved("ford_ranger_px")!!
        assertEquals(5000f, GaugeSpec.of(Gauge.RPM).max, 0f)
    }

    @Test fun aProfilesTextNamesTheCar() {
        assertEquals(Vehicle("Ford", 2023, "Ranger"), catalog.find("Ford Ranger 2023 SYNC 4A"))
        assertEquals(Vehicle("Toyota", null, "Fortuner"), catalog.find("my toyota fortuner"))
        assertEquals("a year alone in the resolution is not one", null, catalog.find("Ford 1280x2000px")?.year)
        assertNull(catalog.find("800x1280 @ 160 dpi"))
        assertNull("whole words only", catalog.find("Fordham"))
    }

    @Test fun theCarProfileInUseDecidesWhichCarTheGaugesRead() {
        val shared = GaugeCar.Choice(Vehicle("Ford", 2023, "Ranger", "2.0 diesel"), "generic_obd2")
        val own = GaugeCar.Choice(null, "generic_obd2")
        val ranger = Vehicle("Ford", 2023, "Ranger")
        val fortuner = Vehicle("Toyota", 2020, "Fortuner")
        assertEquals("a choice made for the profile wins, even an empty one", own, GaugeCar.resolve(own, fortuner, shared))
        assertEquals("the same car keeps its engine and gauge set", shared, GaugeCar.resolve(null, ranger, shared))
        assertEquals("another car is not read as the shared one", GaugeCar.Choice(fortuner, null), GaugeCar.resolve(null, fortuner, shared))
        assertEquals("a profile that names no car shares", shared, GaugeCar.resolve(null, null, shared))
    }
}
