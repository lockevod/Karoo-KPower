package com.enderthor.kpower.vdevice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Salida 2026-11-15 (MTB): en repechos cortos la posición sobre el perfil de ruta se desplaza 30–50 m
 * y la pendiente de ruta sale con el signo contrario (ruta −6 %, barómetro y Karoo +10 %) → est 0 W
 * con 200 W reales. Contra la potencia medida, alt/Karoo ganó 155 de 166 desacuerdos.
 */
class RouteGradeGuardTest {
    @Test fun `route trusted when it agrees with altitude`() =
        assertTrue(RouteGradeGuard().trusted(route = 9.0, alt = 10.0, karoo = 10.5))

    /** Same tick repeated: rejection needs [n] consecutive disagreeing ticks. */
    private fun RouteGradeGuard.feed(n: Int, route: Double, alt: Double?, karoo: Double?) =
        (1..n).map { trusted(route, alt, karoo) }.last()

    @Test fun `sustained disagreement rejects route`() =
        assertFalse(RouteGradeGuard().feed(4, route = -6.4, alt = 10.3, karoo = 10.9))

    @Test fun `short disagreement at a ramp entry keeps route`() {
        // Codex sequence: entering a real 10 % ramp, route already ~6, alt/karoo still ~0-1 and agreeing.
        val g = RouteGradeGuard()
        assertTrue(g.trusted(route = 6.3, alt = 1.0, karoo = 0.0))
        assertTrue(g.trusted(route = 8.6, alt = 2.5, karoo = 0.2))
        assertTrue(g.trusted(route = 9.5, alt = 4.5, karoo = 0.5))   // alt pulls away from karoo → agreement gone
        assertTrue(g.trusted(route = 9.8, alt = 6.5, karoo = 1.5))
    }

    @Test fun `stale karoo grade cannot outvote route`() =
        assertTrue(RouteGradeGuard().feed(10, route = -6.0, alt = 10.0, karoo = null))

    @Test fun `route trusted when alt and karoo disagree with each other`() =
        assertTrue(RouteGradeGuard().trusted(route = -6.0, alt = 10.0, karoo = 2.0))

    @Test fun `route trusted without altitude grade`() =
        assertTrue(RouteGradeGuard().trusted(route = -6.0, alt = null, karoo = 10.0))

    @Test fun `small disagreement keeps route`() =
        assertTrue(RouteGradeGuard().trusted(route = 6.0, alt = 10.0, karoo = 10.0))

    @Test fun `hysteresis - once rejected, needs to come within 3pp to be trusted again`() {
        val g = RouteGradeGuard()
        assertFalse(g.feed(4, route = 4.0, alt = 10.0, karoo = 10.0))   // 6 pp off, sustained → reject
        assertFalse(g.trusted(route = 5.5, alt = 10.0, karoo = 10.0))   // 4.5 pp: would pass fresh, still rejected
        assertTrue(g.trusted(route = 7.5, alt = 10.0, karoo = 10.0))    // 2.5 pp → trusted again
        assertTrue(g.trusted(route = 5.5, alt = 10.0, karoo = 10.0))    // 4.5 pp, trusting state → keeps route
    }

    @Test fun `measured sources disagreeing releases the rejection`() {
        val g = RouteGradeGuard()
        assertFalse(g.feed(4, route = -6.0, alt = 10.0, karoo = 10.0))
        assertTrue(g.trusted(route = -6.0, alt = 10.0, karoo = 2.0))
        assertTrue(g.trusted(route = 5.5, alt = 10.0, karoo = 10.0))
    }
}
