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
 * Fuente de pendiente por tick: ALTITUD > RUTA > grade del Karoo.
 *
 * La ruta va detrás de la altitud porque, medido contra un medidor real en dos marchas MTB
 * (2026-11-15 y 2026-12-06, `RideReplayTest`, pareado por pendiente neutral), la altitud dio menos
 * RMSE en TODOS los tramos (subida >6 %: 87,5 → 40,1 W) y mejor energía en subida (−10,7 % → −1,5 %).
 * El perfil de la ruta es más suave que el terreno y su posición puede ir desfasada (06-dic: ~10 s).
 * La ruta queda para cuando no hay pendiente de altitud (parado, sin stream de elevación).
 * [compensated] es la salida del compensador (altitud si la hay, si no el grade del Karoo).
 */
fun selectGrade(altGrade: Double?, compensated: Double, routeGrade: Double?): Pair<Double, String> = when {
    altGrade != null -> compensated to "alt"
    routeGrade != null -> routeGrade to "route"
    else -> compensated to "karoo"
}
