package com.enderthor.kpower.vdevice

import org.junit.Assert.assertEquals
import org.junit.Test

class GradeSourceTest {
    @Test
    fun `altitude wins over a route grade`() {
        assertEquals(4.0 to "alt", selectGrade(altGrade = 3.5, compensated = 4.0, routeGrade = -6.0))
    }

    @Test
    fun `route only when the altitude grade is missing`() {
        assertEquals(-6.0 to "route", selectGrade(altGrade = null, compensated = 2.0, routeGrade = -6.0))
    }

    @Test
    fun `neither altitude nor route falls back to the Karoo grade`() {
        assertEquals(2.0 to "karoo", selectGrade(altGrade = null, compensated = 2.0, routeGrade = null))
    }
}
