package com.enderthor.kpower.data

import org.junit.Assert.assertEquals
import org.junit.Test

class BikeMassKgTest {
    private fun mass(s: String) =
        ConfigData(0, "b", true, s, "0.005", "0.8", "0.4", "2", "", "200").bikeMassKg()

    @Test fun `typed value with dot or comma is used`() {
        assertEquals(8.5, mass("8.5"), 1e-9)
        assertEquals(8.5, mass(" 8,5 "), 1e-9)
    }
    @Test fun `blank zero or garbage falls back to default`() {
        listOf("", "  ", "0", "-3", "abc", "NaN").forEach {
            assertEquals(it, DEFAULT_BIKE_MASS_KG, mass(it), 1e-9)
        }
    }
}
