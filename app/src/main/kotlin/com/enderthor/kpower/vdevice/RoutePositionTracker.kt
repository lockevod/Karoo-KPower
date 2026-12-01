package com.enderthor.kpower.vdevice

/**
 * Posición autoritativa a lo largo de la ruta navegada (patrón RouteGraph/KGhost):
 *
 *     distanceAlongRoute = routeDistance − DISTANCE_TO_DESTINATION
 *
 * Devuelve `null` (→ el llamante usa la pendiente de altitud/barométrica) cuando el dato NO es fiable:
 *  - `onRoute` = false → el ciclista está fuera de la ruta.
 *  - `rejoinDistanceM` != null → mid-rejoin: el "restante" es relativo al punto de reenganche, no a la
 *    ruta plana, así que la distancia recorrida quedaría mal.
 *  - fuera de rango [0, routeDistance] → dato incoherente.
 *
 * Sin estado (la posición es una función de las señales del instante).
 */
object RoutePositionTracker {
    fun distanceAlong(
        routeDistanceM: Double,
        distanceToDestinationM: Double,
        onRoute: Boolean,
        rejoinDistanceM: Double?,
    ): Double? {
        if (!onRoute || rejoinDistanceM != null) return null
        val d = routeDistanceM - distanceToDestinationM
        if (!d.isFinite() || d < 0.0 || d > routeDistanceM) return null
        return d
    }
}

/**
 * ¿Fiarse de la pendiente de ruta en este tick? No, si las dos pendientes medidas (altitud y grade
 * del Karoo, ambas frescas) coinciden entre sí y la de ruta se aparta mucho DE FORMA SOSTENIDA:
 * entonces lo que falla es la POSICIÓN sobre el perfil (repechos cortos, salida 2026-11-15: ruta −6 %
 * con +10 % real durante 10–20 s → est 0 W). Medido contra potencia real: alt/Karoo acertó 155 de 166
 * desacuerdos (MAE 40 W vs 168 W).
 * - Entrada sostenida (REJECT_AFTER_TICKS): al empezar una rampa, altitud y Karoo van ~2–3 s por
 *   detrás y coinciden entre sí en el valor viejo; un desacuerdo corto es ese retraso, no la ruta.
 * - Histéresis de salida (vuelve a fiarse < 3 pp) para no alternar de fuente tick a tick.
 * [karoo] null = grade del Karoo no fresco (retenido/caducado): sin dos medidas, se confía en la ruta.
 */
class RouteGradeGuard {
    private var rejecting = false
    private var disagreeTicks = 0

    fun trusted(route: Double, alt: Double?, karoo: Double?): Boolean {
        if (alt == null || karoo == null || kotlin.math.abs(alt - karoo) >= MEASURED_AGREE_PP) {
            rejecting = false; disagreeTicks = 0
            return true
        }
        val off = kotlin.math.abs(route - (alt + karoo) / 2.0)
        if (rejecting) {
            if (off <= ROUTE_RETRUST_PP) { rejecting = false; disagreeTicks = 0 }
        } else {
            disagreeTicks = if (off > ROUTE_DISAGREE_PP) disagreeTicks + 1 else 0
            if (disagreeTicks >= REJECT_AFTER_TICKS) rejecting = true
        }
        return !rejecting
    }
}

private const val MEASURED_AGREE_PP = 3.0
private const val ROUTE_DISAGREE_PP = 5.0
private const val ROUTE_RETRUST_PP = 3.0
private const val REJECT_AFTER_TICKS = 4
