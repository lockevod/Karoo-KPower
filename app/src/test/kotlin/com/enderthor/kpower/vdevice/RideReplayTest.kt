package com.enderthor.kpower.vdevice

import com.enderthor.kpower.data.KarooSurface
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Replay de una marcha REAL a través de la cadena de estimación de producción.
 *
 * Fixture: `ride-2026-09-06-mtb.csv`, exportado del FIT del Karoo de la salida del 2026-09-06
 * (MTB Spark, 24,9 km / 869 m, Garmin Rally 200 emparejado NATIVO por ANT+). La columna
 * `real_power_w` es el medidor real, así que sirve de verdad-terreno para la estimación.
 *
 * Esa salida no grabó `est_power` (el toggle de modo comparación estaba OFF), así que este replay
 * es la única forma de puntuar el algoritmo sobre ella — y de detectar regresiones sin salir a rodar.
 *
 * Reproduce el bucle de [PowerEstimationEngine] (el de `.sample(1 s)`; el FIT ya viene a 1 Hz).
 * NO cubre: grade de ruta (Fase 2 — sin navegación), viento (sin dato), clasificación de superficie
 * en vivo (sin tiles offline → cae al preset, que es lo que hace el motor sin datos de mapa).
 */
class RideReplayTest {

    // Config real del rider (kpower_bikes.json, bici "Spark") + perfil del Karoo.
    private companion object {
        const val BIKE_MASS = 14.4   // techo del rider: bici 11 + pedales 0,4 + bidones 1,2 + herram. 0,5 + ruedas ~1,3
        const val CRR = 0.0098
        const val CD = 0.90
        const val FRONTAL_AREA = 0.527
        const val POWER_LOSS = 0.025          // 2.5 %
        const val FTP = 232.0                 // threshold_power del perfil (useProfileFtp = true)
        val SURFACE = KarooSurface.GRAVEL     // preset; useRouteSurface sin datos vivos → preset

        // Peso del ciclista, del perfil del Karoo (confirmado por el rider: 69 kg).
        // OJO: es el peso DESNUDO del perfil. La masa que realmente sube la cuesta incluye
        // casco, zapatillas, ropa, bidones, mochila y herramientas — en MTB fácilmente +3..5 kg,
        // que el modelo no ve y aparecen como sesgo negativo (ver `sensibilidad al peso`).
        const val RIDER_MASS = 70.0

        // Espejo de las constantes privadas del motor.
        const val MIN_SPEED_FOR_POWER_MS = 0.8
        const val MIN_MOVING_TICKS = 2
        const val KAROO_TEMP_BIAS_C = 5.0
    }

    private data class Tick(
        val tMs: Long, val speed: Double?, val alt: Double?,
        val cadence: Double?, val tempC: Double?, val grade: Double?, val realW: Double?,
        // Meteo RECONSTRUIDA (no la que consumió el motor). Producción prefiere HEADWIND
        // (`preferHeadwind` es true por defecto, ConfigData.kt:148) y sólo cae a su propio
        // Open-Meteo si Headwind no está o no emite — y en el dispositivo del rider Headwind
        // SÍ estaba instalado durante esta marcha. Además producción conserva un snapshot
        // hasta moverse/caducar, mientras aquí se interpolan valores horarios por tick desde
        // un único centroide. La fórmula del frontal sí es la de `headwindFlow`:
        // ws * cos(wind_dir_from - rumbo), cuantizado a 0.1 m/s.
        // Es una banda de sensibilidad razonable, NO una ejecución de producción: escalar el
        // viento x0..x2 mueve el trabajo entre -5 % y +1 %. Ver tools/fit_to_replay_fixture.py.
        val headwind: Double?, val wxTempC: Double?, val wxPressureHpa: Double?,
        // Superficie EFECTIVA que usó el motor (SURFACE effective= del log). Solo la tienen los
        // fixtures grabados con la superficie viva funcionando; los demás caen al preset.
        val surface: KarooSurface? = null,
        // Solo fixtures con log de diagnóstico: est_power que grabó el dispositivo y la pendiente
        // `used=` del log (incluye la de RUTA, que este replay no reproduce).
        val deviceEstW: Double? = null, val deviceSlopePct: Double? = null,
        val deviceSlopeSrc: String? = null,
    )

    private fun load(fixture: String = "ride-2026-09-06-mtb.csv"): List<Tick> {
        val txt = javaClass.classLoader!!.getResourceAsStream(fixture)!!
            .bufferedReader().readLines()
        return txt.drop(1).filter { it.isNotBlank() }.map { line ->
            val c = line.split(",")
            fun d(i: Int) = c.getOrNull(i)?.takeIf { it.isNotEmpty() }?.toDouble()
            Tick(c[0].toLong(), d(1), d(2), d(3), d(4), d(5), d(6), d(7), d(8), d(9),
                c.getOrNull(10)?.takeIf { it.isNotEmpty() }?.let { KarooSurface.valueOf(it) },
                d(11), d(12), c.getOrNull(13)?.takeIf { it.isNotEmpty() })
        }
    }

    /** Devuelve la potencia estimada por tick, con la MISMA secuencia que el motor. */
    /**
     * Fuente de pendiente. LEGACY reproduce el código PRE-FIX (`48bd68f^`), que era un
     * `GradeSmoother` pelado sobre el grade del Karoo, SIN lead: es el único baseline honesto
     * para medir la ganancia del fix. KAROO_LEAD es el pipeline actual sin la fuente altitud
     * (aísla sólo la aportación del deriver, NO el fix completo).
     */
    private enum class GradeSrc { ALTITUDE, KAROO_LEAD, LEGACY }

    private fun replay(
        ticks: List<Tick>, riderMass: Double, gradeSrc: GradeSrc = GradeSrc.ALTITUDE,
        calibrator: FieldCalibrator? = null, powerLoss: Double = POWER_LOSS,
        // null = los de producción para la fuente de altitud (PowerEstimationEngine.kt:117).
        leadSeconds: Double? = null, tauMs: Double? = null, derivTauMs: Double? = null,
        // Si se pasa, recibe la pendiente REALMENTE USADA por tick. Necesario para agrupar por
        // terreno: agrupar por el grade crudo del Karoo (~6 s tarde) mientras la estimación se
        // calculó con el de altitud asigna muestras al cubo equivocado, y como la potencia
        // correlaciona con la pendiente, eso infla el error aparente de bajada y llano.
        slopesOut: DoubleArray? = null,
        // Factor de rodadura por superficie; por defecto el de producción (KarooSurface.factor).
        surfaceFactor: (KarooSurface) -> Double = { it.factor },
        // Si se pasa, sustituye la pendiente calculada (p. ej. la `used=` del dispositivo).
        slopeIn: DoubleArray? = null,
        // Experimento: pedaleando, una deceleración no resta potencia (la disipan frenos/terreno).
        clampDecelWhilePedaling: Boolean = false,
        // Experimento físico: pedaleando, solo esta fracción de la deceleración resta potencia
        // (el resto lo disipan frenos/terreno). 1 = producción, 0 = clampDecelWhilePedaling.
        decelFactorWhilePedaling: Double = 1.0,
        // Experimento: pedaleando y en movimiento, la potencia no baja de este suelo (W). Solo fuera
        // de asfalto si [floorOffroadOnly].
        pedalFloorW: Double = 0.0, floorOffroadOnly: Boolean = false,
    ): DoubleArray {
        val accelerationTracker = AccelerationTracker()
        val gradeHold = GradeHold()
        // Por defecto, los parámetros EXACTOS de producción (PowerEstimationEngine.kt:117) en el
        // brazo de altitud y (1500, 4) en los brazos que leen el grade del Karoo — que es como los
        // sintonizó cada ruta en su momento. OJO: dar a cada brazo un lead distinto CONFUNDE el A/B
        // (cambian dos variables a la vez), así que el A/B también publica la comparación a lead
        // IGUALADO, que es la limpia. Ver `A/B de fuente a lead igualado`.
        val gradeCompensator = GradeLeadCompensator(
            tauMs = tauMs ?: if (gradeSrc == GradeSrc.ALTITUDE) ALT_GRADE_TAU_MS else 1_500.0,
            leadSeconds = leadSeconds ?: if (gradeSrc == GradeSrc.ALTITUDE) ALT_GRADE_LEAD_S else 4.0,
            derivTauMs = derivTauMs ?: if (gradeSrc == GradeSrc.ALTITUDE) ALT_GRADE_DERIV_TAU_MS else 3_000.0,
        )
        val altitudeGradeDeriver = AltitudeGradeDeriver()
        val cadenceGate = CadenceGate()
        // LEGACY = `GradeSmoother()` por defecto, idéntico a 48bd68f^:111 (verificado en git).
        val legacySmoother = GradeSmoother()

        var movingTicks = 0
        var lastGoodElevation = 0.0
        val out = DoubleArray(ticks.size)

        ticks.forEachIndexed { i, t ->
            val nowMs = t.tMs
            val speedMs = t.speed ?: 0.0
            if (t.speed != null) {
                if (speedMs >= MIN_SPEED_FOR_POWER_MS) {
                    if (movingTicks < MIN_MOVING_TICKS) movingTicks++
                } else movingTicks = 0
            }
            val moving = movingTicks >= MIN_MOVING_TICKS
            val acceleration = accelerationTracker.update(speedMs, nowMs)

            val reseedForHold = gradeHold.update(
                streaming = t.grade != null, streamValue = t.grade ?: 0.0, nowMs = nowMs,
            )
            val lastGoodSlope = gradeHold.slopePercent
            if (t.alt != null) lastGoodElevation = t.alt
            val heldElevation = lastGoodElevation

            val altGrade = if (gradeSrc == GradeSrc.ALTITUDE && t.alt != null)
                altitudeGradeDeriver.update(speedMs, heldElevation, nowMs) else null
            if (reseedForHold || gradeHold.noteAltGradeAvailable(altGrade != null))
                gradeCompensator.reseed()
            val compensated = gradeCompensator.update(altGrade ?: lastGoodSlope, nowMs)
            val slopePercent = slopeIn?.get(i)?.takeIf { it.isFinite() }
                ?: if (gradeSrc == GradeSrc.LEGACY) legacySmoother.update(lastGoodSlope, nowMs) else compensated
            slopesOut?.set(i, slopePercent)

            val isPedaling = if (t.cadence != null) cadenceGate.update(t.cadence, nowMs)
                else cadenceGate.updateAbsent(nowMs, moving)

            val est = CyclingWattageEstimator(
                slope = slopePercent / 100,
                totalMass = riderMass + BIKE_MASS,
                rollingResistanceCoefficient = CRR,
                dragCoefficient = CD,
                frontalArea = FRONTAL_AREA,
                speed = speedMs,
                windSpeed = t.headwind ?: 0.0,
                powerLoss = powerLoss,
                elevation = heldElevation,
                ftp = FTP,
                isPedaling = isPedaling,
                surface = surfaceFactor(t.surface ?: SURFACE),
                isforcepower = false,
                // Temperatura y presión de Open-Meteo, como production (`bundle.weatherTempC` /
                // `weatherPressureHpa` son la PRIMERA opción, independientes de useKarooTemp).
                // Ojo: con presión no nula airDensity IGNORA la altitud (PhysicsModels.kt:24), así
                // que production aplica la presión de un punto a toda la marcha (50-433 m aquí).
                // Se replica el comportamiento real, no el ideal.
                temperatureC = t.wxTempC,
                pressurePa = t.wxPressureHpa?.times(100.0),
                acceleration = when {
                    clampDecelWhilePedaling && isPedaling -> maxOf(0.0, acceleration)
                    isPedaling && acceleration < 0.0 -> acceleration * decelFactorWhilePedaling
                    else -> acceleration
                },
            )
            val surf = t.surface ?: SURFACE
            // Producción: suelo = est.pedallingFloorW() en movimiento (PowerEstimationEngine). Los brazos
            // experimentales lo sustituyen por un valor fijo; pedalFloorW < 0 lo desactiva (pre-suelo).
            val floor = when {
                !moving -> 0.0
                pedalFloorW < 0.0 -> 0.0
                pedalFloorW == 0.0 -> est.pedallingFloorW(cadenceMeasured = pedallingFloorEligible(
                    moving, t.speed != null, t.cadence != null, msSinceCadence = 0))
                isPedaling && (!floorOffroadOnly || surf != KarooSurface.ASPHALT) -> pedalFloorW
                else -> 0.0
            }
            out[i] = maxOf(floor, est.calculateCyclingWattage())
            // Alimenta el calibrador de campo con la potencia REAL, igual que hace el motor
            // (engine.realPowerProvider) cuando hay un medidor activo.
            // D6: production sólo alimenta el calibrador con pendiente FRESCA — un grade
            // retenido (stale) sesga el residuo (PowerEstimationEngine.kt:466-472).
            val gradeFresh = altGrade != null || t.grade != null
            if (calibrator != null && t.realW != null && gradeFresh) {
                est.calibrationRegressors(t.realW)?.let { (y, x1, x2) ->
                    calibrator.add(y, x1, x2, t.surface ?: SURFACE)
                }
            }
        }
        return out
    }

    private fun np(s: List<Double>): Double {
        if (s.size < 30) return 0.0
        val r = (29 until s.size).map { i -> s.subList(i - 29, i + 1).average() }
        return r.sumOf { it.pow(4) }.div(r.size).pow(0.25)
    }

    private fun corr(a: List<Double>, b: List<Double>): Double {
        val ma = a.average(); val mb = b.average()
        val cov = a.indices.sumOf { (a[it] - ma) * (b[it] - mb) }
        val sa = sqrt(a.sumOf { (it - ma).pow(2) }); val sb = sqrt(b.sumOf { (it - mb).pow(2) })
        return if (sa == 0.0 || sb == 0.0) 0.0 else cov / (sa * sb)
    }

    @Test
    fun `replay de la marcha real contra el medidor`() {
        val ticks = load()
        val est = replay(ticks, RIDER_MASS)

        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        val model = idx.map { est[it] }
        val err = real.indices.map { model[it] - real[it] }
        val bias = err.average()
        val rmse = sqrt(err.sumOf { it * it } / err.size)

        fun smooth(s: List<Double>) = (29 until s.size).map { i -> s.subList(i - 29, i + 1).average() }
        val r30 = smooth(real); val m30 = smooth(model)
        val e30 = r30.indices.map { m30[it] - r30[it] }

        println("=== REPLAY 2026-09-06 (rider ${RIDER_MASS} kg + bici $BIKE_MASS kg) ===")
        println("  n=${idx.size}")
        println("  real  avg=%.1f W  NP=%.0f W  trabajo=%.0f kJ".format(real.average(), np(real), real.sum() / 1000))
        println("  est   avg=%.1f W  NP=%.0f W  trabajo=%.0f kJ  (%+.1f %%)".format(
            model.average(), np(model), model.sum() / 1000, 100.0 * model.sum() / real.sum() - 100.0))
        println("  1 s : sesgo=%+.1f W  RMSE=%.1f W  r=%.3f".format(bias, rmse, corr(real, model)))
        println("  30 s: sesgo=%+.1f W  RMSE=%.1f W  r=%.3f".format(
            e30.average(), sqrt(e30.sumOf { it * it } / e30.size), corr(r30, m30)))

        // Umbrales de regresión: holgados a propósito — vigilan que un cambio del algoritmo no
        // degrade la marcha real, no clavan el resultado actual. Apretar cuando se afine.
        assert(abs(bias) < 25.0) { "sesgo fuera de rango: $bias W" }
        assert(corr(r30, m30) > 0.90) { "correlación a 30 s degradada: ${corr(r30, m30)}" }
    }

    /** A/B de la Fase 1: grade derivado de la altitud vs el grade (retrasado) del Karoo. */
    @Test
    fun `la cadena de altitud mejora sobre el grade del Karoo`() {
        val ticks = load()
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        fun smooth(s: List<Double>) = (29 until s.size).map { i -> s.subList(i - 29, i + 1).average() }
        val r30 = smooth(real)

        println("=== A/B fuente de pendiente (rider ${RIDER_MASS} kg) ===")
        val scores = listOf(GradeSrc.ALTITUDE, GradeSrc.KAROO_LEAD, GradeSrc.LEGACY).map { src ->
            val e = replay(ticks, RIDER_MASS, src)
            val model = idx.map { e[it] }
            val err = real.indices.map { model[it] - real[it] }
            val m30 = smooth(model)
            val rmse = sqrt(err.sumOf { it * it } / err.size)
            val r1 = corr(real, model); val r2 = corr(r30, m30)
            val label = when (src) {
                GradeSrc.ALTITUDE   -> "altitud (actual)"
                GradeSrc.KAROO_LEAD -> "Karoo + lead"
                GradeSrc.LEGACY     -> "PRE-FIX (48bd68f^)"
            }
            println("  %-19s sesgo=%+6.1f W  RMSE=%5.1f W  r(1s)=%.3f  r(30s)=%.3f".format(
                label, err.average(), rmse, r1, r2))
            Triple(rmse, r1, r2)
        }
        val (alt, karooLead, legacy) = Triple(scores[0], scores[1], scores[2])
        println("  -> fix COMPLETO vs pre-fix: RMSE %.1f -> %.1f W (%+.1f %%), r(1s) %.3f -> %.3f".format(
            legacy.first, alt.first, 100.0 * alt.first / legacy.first - 100.0, legacy.second, alt.second))
        // La aportación de la FUENTE, a lead igualado (misma tau, mismo lead y misma derivTau en ambos brazos).
        // Comparar altitud@(1000,2) contra Karoo@(1500,4) mezclaría fuente y sintonía.
        for ((tau, lead) in listOf(1_000.0 to 2.0, 1_500.0 to 4.0)) {
            val a = idx.map { replay(ticks, RIDER_MASS, GradeSrc.ALTITUDE, leadSeconds = lead, tauMs = tau, derivTauMs = ALT_GRADE_DERIV_TAU_MS)[it] }
            val k = idx.map { replay(ticks, RIDER_MASS, GradeSrc.KAROO_LEAD, leadSeconds = lead, tauMs = tau, derivTauMs = ALT_GRADE_DERIV_TAU_MS)[it] }
            fun rmse(m: List<Double>) = sqrt(real.indices.sumOf { (m[it] - real[it]).pow(2) } / real.size)
            println("  -> fuente, a lead igualado (tau=%.0f L=%.0f): Karoo %.1f -> altitud %.1f W (%+.1f %%)".format(
                tau, lead, rmse(k), rmse(a), 100.0 * rmse(a) / rmse(k) - 100.0))
        }
        assert(alt.first < legacy.first) { "el fix NO mejora el RMSE sobre pre-fix" }
        assert(alt.second > legacy.second) { "el fix NO mejora la correlación sobre pre-fix" }
    }

    /**
     * Desviación PORCENTUAL respecto al medidor real: agregados de marcha y, sobre todo, la
     * distribución del error en ventanas — que es lo que de verdad nota el rider (un % sobre
     * muestras de 1 s no significa nada cuando la mitad son ceros de bajada).
     */
    @Test
    fun `desviacion porcentual respecto al medidor real`() {
        val ticks = load()
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }

        // 69 kg = perfil tal cual. 74 kg = perfil + ~5 kg de equipo (casco, ropa, bidones, mochila),
        // que es la masa que realmente sube la cuesta.
        for (mass in listOf(RIDER_MASS, RIDER_MASS + 5.0)) {
            val slopes = DoubleArray(ticks.size)
            val e = replay(ticks, mass, slopesOut = slopes)
            val model = idx.map { e[it] }
            val tag = if (mass == RIDER_MASS) "perfil ${mass.toInt()} kg" else "${mass.toInt()} kg (+equipo)"
            println("=== desviacion % — $tag ===")
            println("  trabajo total : %+.1f %%   (%.0f vs %.0f kJ)".format(
                100.0 * model.sum() / real.sum() - 100.0, model.sum() / 1000, real.sum() / 1000))
            println("  potencia media: %+.1f %%   (%.1f vs %.1f W)".format(
                100.0 * model.average() / real.average() - 100.0, model.average(), real.average()))
            println("  NP            : %+.1f %%   (%.0f vs %.0f W)".format(
                100.0 * np(model) / np(real) - 100.0, np(model), np(real)))

            // Ventanas de 60 s con esfuerzo real (>= 50 W): distribución del error relativo.
            val win = 60
            val pct = (win until real.size step win).mapNotNull { i ->
                val r = real.subList(i - win, i).average()
                val m = model.subList(i - win, i).average()
                if (r >= 50.0) 100.0 * m / r - 100.0 else null
            }.sorted()
            fun q(f: Double) = pct[((pct.size - 1) * f).toInt()]
            println("  ventanas de 60 s con esfuerzo (n=${pct.size}):")
            println("    mediana %+.1f %%   P25 %+.1f %%   P75 %+.1f %%   P10 %+.1f %%   P90 %+.1f %%".format(
                q(0.5), q(0.25), q(0.75), q(0.10), q(0.90)))
            println("    dentro de ±10 %%: %.0f %%   dentro de ±20 %%: %.0f %%".format(
                100.0 * pct.count { abs(it) <= 10 } / pct.size,
                100.0 * pct.count { abs(it) <= 20 } / pct.size))
            // Gate revert-sensitive: sin esto la suite sigue verde aunque el estimador se
            // degrade. Holgado a propósito (la meteo reconstruida ya vale ~1 %), pero atrapa
            // una regresión de escala real.
            if (mass == RIDER_MASS) {
                val dev = 100.0 * model.sum() / real.sum() - 100.0
                assert(abs(dev) < 8.0) { "desviacion de trabajo fuera de rango: $dev %" }
            }

            // DESGLOSE POR TERRENO. El agregado es una media ponderada dominada por la subida
            // (~91 % de la energía), así que por sí solo no dice dónde falla el modelo.
            // Se agrupa por la pendiente REALMENTE USADA, no por el grade crudo del Karoo:
            // agrupar por el crudo (6 s tarde) daba bajada −32 % / subidas −0,5 %, que es un
            // ARTEFACTO de asignación de cubo. Con la pendiente usada el déficit está mucho más
            // repartido y las subidas cargan la mayor parte de él.
            println("  por TERRENO (energía, agrupado por la pendiente USADA):")
            for ((lo, hi, lbl) in listOf(
                Triple(-99.0, -2.0, "bajada < -2 %"), Triple(-2.0, 2.0, "llano -2..2 %"),
                Triple(2.0, 6.0, "subida 2-6 %"), Triple(6.0, 99.0, "subida > 6 %"),
            )) {
                val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
                if (sel.size < 30) continue
                val rk = sel.sumOf { real[it] } / 1000.0
                val mk = sel.sumOf { model[it] } / 1000.0
                println("    %-16s n=%5d  real=%6.1f kJ  est=%6.1f kJ  -> %+6.1f %%  (deficit %+5.1f kJ)".format(
                    lbl, sel.size, rk, mk, 100.0 * mk / rk - 100.0, mk - rk))
            }

            // Por banda de esfuerzo real (media de 30 s, para no puntuar ruido de 1 s).
            fun sm(s: List<Double>) = (29 until s.size).map { i -> s.subList(i - 29, i + 1).average() }
            val r30 = sm(real); val m30 = sm(model)
            println("  por banda de potencia real (medias de 30 s):")
            for ((lo, hi) in listOf(0.0 to 50.0, 50.0 to 150.0, 150.0 to 250.0, 250.0 to 1e9)) {
                val sel = r30.indices.filter { r30[it] >= lo && r30[it] < hi }
                if (sel.size < 30) continue
                val rr = sel.sumOf { r30[it] } / sel.size
                val mm = sel.sumOf { m30[it] } / sel.size
                val lbl = if (hi > 1e8) ">${lo.toInt()} W" else "${lo.toInt()}-${hi.toInt()} W"
                println("    %-10s n=%5d  real=%6.1f  est=%6.1f  -> %+.1f %%".format(
                    lbl, sel.size, rr, mm, 100.0 * mm / rr - 100.0))
            }
        }
    }

    /**
     * Corre el FieldCalibrator REAL sobre la marcha: es exactamente lo que `logCalibration` habría
     * escrito en el log de diagnóstico durante la salida. Ajusta CdA y el Crr efectivo por superficie
     * a partir de la potencia real, así que dice si los coeficientes cuadran con la masa declarada.
     */
    @Test
    fun `calibracion de campo sobre la marcha real`() {
        val ticks = load()
        // Barrido de masa: el ajuste no puede separar masa de Crr por sí solo (ambos entran en el
        // término de rodadura), PERO el término aero NO depende de la masa. Así que si al subir la
        // masa el Crr ajustado vuelve al configurado, el problema era la masa; si se queda alto,
        // es el neumático/terreno.
        for (rm in listOf(RIDER_MASS, RIDER_MASS + 5.0)) {
            val cal = FieldCalibrator()
            replay(ticks, rm, calibrator = cal)
            val fit = cal.result()
            println("=== calibracion de campo (masa declarada ${(rm + BIKE_MASS).toInt()} kg) ===")
            if (fit == null) { println("  sin ajuste (muestras: ${cal.sampleCount()})"); continue }
            printFit(fit)
        }
    }

    private fun printFit(fit: FieldCalibrator.Fit) {
        run {
            println("  muestras=${fit.samples}")
        println("  CdA ajustado = %.3f ± %.3f  (fiable=%b)   |  configurado = %.3f".format(
            fit.cda, fit.cdaSe, fit.cdaReliable, CD * FRONTAL_AREA))
        for (sc in fit.perSurface) {
            val cfg = CRR * SURFACE.factor
            println("  Crr_eff %-8s = %s ± %s  (n=%d, suficiente=%b, fiable=%b)  |  configurado = %.5f".format(
                sc.surface.name,
                sc.crrEff?.let { "%.5f".format(it) } ?: "—",
                sc.crrSe?.let { "%.5f".format(it) } ?: "—",
                sc.samples, sc.sufficient, sc.reliable, cfg))
            if (sc.crrEff != null) println("     -> ratio ajustado/configurado = %.2f".format(sc.crrEff!! / cfg))
        }
        println("  -> ratio CdA ajustado/configurado = %.2f".format(fit.cda / (CD * FRONTAL_AREA)))
        }
    }

    /**
     * Masa vs pérdidas de transmisión. El rider ha acotado la masa: bici 11 + pedales 0,4 +
     * bidones 1,2 + herramientas 0,5 + ruedas ~1,3 = 14,4 kg COMO MÁXIMO, más 1 kg de casco,
     * teléfono y vestimenta sobre los 69 kg de báscula. Techo real = 70 + 14,4 = 84,4 kg,
     * que es el límite superior que barre este test.
     *
     * Si con ese techo sigue faltando potencia, no es masa: es pérdida que el modelo de Martin
     * no tiene (transmisión sucia de MTB, y sobre todo el trabajo que se traga la suspensión y
     * el terreno roto). `powerLoss` es el único parámetro que representa eso, y 2,5 % es un
     * valor de carretera.
     */
    @Test
    fun `masa vs perdidas de transmision`() {
        val ticks = load()
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        println("=== masa real acotada vs powerLoss (%% de desviacion en trabajo) ===")
        println("  masa total |  2,5 %%    4,0 %%    5,0 %%    6,0 %%    7,0 %%")
        for (rm in listOf(69.0, 70.0)) {
            val row = StringBuilder("  %5.1f kg   |".format(rm + BIKE_MASS))
            for (pl in listOf(0.025, 0.040, 0.050, 0.060, 0.070)) {
                val e = replay(ticks, rm, powerLoss = pl)
                val model = idx.map { e[it] }
                row.append(" %+6.1f  ".format(100.0 * model.sum() / real.sum() - 100.0))
            }
            println(row)
        }
        println("  (69 kg = bascula; 70 kg = + casco, telefono y vestimenta. bici = $BIKE_MASS kg)")

        // ¿Un multiplicador global rompe las subidas? Se mide con el agrupamiento CORRECTO
        // (pendiente usada). Con el bucketing viejo la respuesta parecia un si rotundo; hay
        // que comprobarlo, porque las subidas quedan a -1,3/-2,2 % y eso deja margen.
        println("  efecto en el TERRENO (masa ${(RIDER_MASS + BIKE_MASS)} kg):")
        for (pl in listOf(0.025, 0.050)) {
            val slopes = DoubleArray(ticks.size)
            val e = replay(ticks, RIDER_MASS, powerLoss = pl, slopesOut = slopes)
            val model = idx.map { e[it] }
            val parts = listOf(
                Triple(-99.0, -2.0, "bajada"), Triple(-2.0, 2.0, "llano"),
                Triple(2.0, 6.0, "sub2-6"), Triple(6.0, 99.0, "sub>6"),
            ).mapNotNull { (lo, hi, lbl) ->
                val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
                if (sel.size < 30) null else {
                    val r = sel.sumOf { real[it] }; val m = sel.sumOf { model[it] }
                    "%s %+.1f %%".format(lbl, 100.0 * m / r - 100.0)
                }
            }
            println("    powerLoss %.1f %% -> total %+.1f %%  |  %s".format(
                pl * 100, 100.0 * model.sum() / real.sum() - 100.0, parts.joinToString("  ")))
        }
    }

    /** El peso del perfil no está en el FIT: barrido para ver cuánto depende el resultado de él. */
    @Test
    fun `sensibilidad al peso del ciclista`() {
        val ticks = load()
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        println("=== sensibilidad al peso ===")
        for (m in listOf(60.0, 65.0, 70.0, 72.0, 75.0, 80.0, 85.0)) {
            val e = replay(ticks, m)
            val model = idx.map { e[it] }
            val err = real.indices.map { model[it] - real[it] }
            println("  rider %5.1f kg -> sesgo=%+6.1f W  RMSE=%5.1f W  trabajo=%+5.1f %%".format(
                m, err.average(), sqrt(err.sumOf { it * it } / err.size),
                100.0 * model.sum() / real.sum() - 100.0))
        }
    }

    /**
     * Segunda marcha, independiente: 2026-09-20, 24,5 km / 861 m, mismo MTB y mismo medidor.
     * Existe porque el 06-sep por si solo no distingue "falta masa" de "falta Crr", y una segunda
     * salida con otro perfil de terreno si acota.
     *
     * Lo que este test responde: la marcha grabada da -4,9 % de trabajo frente al medidor, con la
     * config REAL del dispositivo (kpower_bikes.json: bikeMass 13). El fixture del 06-sep usa 14,4,
     * que es la cota que el propio rider calculo. Si el barrido cierra el hueco subiendo masa y el
     * Crr ajustado vuelve al configurado, el problema es la masa declarada, no el coeficiente.
     */
    @Test
    fun `la salida del 20-sep acota masa frente a coeficiente`() {
        val ticks = load("ride-2026-09-20-mtb.csv")
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        println("=== 20-sep: sensibilidad al peso (bici $BIKE_MASS kg) ===")
        for (m in listOf(69.0, 70.0, 72.0, 75.0, 78.0)) {
            val e = replay(ticks, m)
            val model = idx.map { e[it] }
            val err = real.indices.map { model[it] - real[it] }
            println("  rider %5.1f kg (total %5.1f) -> sesgo=%+6.1f W  RMSE=%5.1f W  trabajo=%+5.1f %%".format(
                m, m + BIKE_MASS, err.average(), sqrt(err.sumOf { it * it } / err.size),
                100.0 * model.sum() / real.sum() - 100.0))
        }
        // La masa NO lo explica todo. El dispositivo rodo con bikeMass 13 + perfil 69 = 82 kg y
        // dio -4,9 % medido; el replay a 83,4 kg da -1,7 %, y la sensibilidad es ~1 %/kg, asi que
        // 1,4 kg no pueden valer 3 puntos. La otra diferencia entre replay y dispositivo es la
        // FUENTE DE PENDIENTE: aqui altitud, alli ruta (96 % de las muestras, src=route). A/B para
        // separar las dos causas, a la masa REAL del dispositivo (67,6 + 14,4 = 82).
        println("=== 20-sep: fuente de pendiente a la masa real del dispositivo (82 kg) ===")
        for (src in listOf(GradeSrc.ALTITUDE, GradeSrc.KAROO_LEAD, GradeSrc.LEGACY)) {
            val e = replay(ticks, 82.0 - BIKE_MASS, src)
            val model = idx.map { e[it] }
            val err = real.indices.map { model[it] - real[it] }
            println("  %-19s sesgo=%+6.1f W  RMSE=%5.1f W  trabajo=%+5.1f %%  r(1s)=%.3f".format(
                src.name, err.average(), sqrt(err.sumOf { it * it } / err.size),
                100.0 * model.sum() / real.sum() - 100.0, corr(real, model)))
        }

        // DESGLOSE POR TERRENO a las dos masas. Obligatorio antes de recomendar nada: el agregado
        // es una media ponderada dominada por la subida, y una sesion anterior ya se equivoco
        // citandolo solo. Si al corregir la masa las subidas se pasan mientras bajada y llano
        // siguen negativos, "poner 16 kg" seria el mismo error con otro numero.
        for (total in listOf(82.0, 85.0)) {
            val slopes = DoubleArray(ticks.size)
            val e = replay(ticks, total - BIKE_MASS, slopesOut = slopes)
            val model = idx.map { e[it] }
            println("=== 20-sep: terreno a %.0f kg (total %+.1f %%) ===".format(
                total, 100.0 * model.sum() / real.sum() - 100.0))
            for ((lo, hi, lbl) in listOf(
                Triple(-99.0, -2.0, "bajada < -2 %"), Triple(-2.0, 2.0, "llano -2..2 %"),
                Triple(2.0, 6.0, "subida 2-6 %"), Triple(6.0, 99.0, "subida > 6 %"),
            )) {
                val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
                if (sel.size < 30) continue
                val rk = sel.sumOf { real[it] } / 1000.0
                val mk = sel.sumOf { model[it] } / 1000.0
                println("    %-16s n=%5d  real=%6.1f kJ  est=%6.1f kJ  -> %+6.1f %%".format(
                    lbl, sel.size, rk, mk, 100.0 * mk / rk - 100.0))
            }
        }

        // Ni la masa ni la pendiente lo cierran del todo. La tercera palanca es powerLoss: 2,5 %
        // es un valor de CARRETERA, y en MTB hay perdida que el modelo de Martin no tiene
        // (transmision bajo carga, y sobre todo lo que se traga la suspension y el terreno roto).
        // Inventario real del rider: bici 11 + pedales 0,4 + liquido 0,2 + bidones 1,45 +
        // herramientas 0,5 + ropa 1,7 + casco 0,35 + movil 0,2 + Karoo 0,16 = 16,0 -> total 85 kg.
        println("=== 20-sep: powerLoss a la masa real inventariada (85 kg) ===")
        for (pl in listOf(0.025, 0.035, 0.045, 0.055)) {
            val e = replay(ticks, 85.0 - BIKE_MASS, powerLoss = pl)
            val model = idx.map { e[it] }
            val err = real.indices.map { model[it] - real[it] }
            println("  powerLoss %.1f %% -> sesgo=%+6.1f W  RMSE=%5.1f W  trabajo=%+5.1f %%".format(
                pl * 100, err.average(), sqrt(err.sumOf { it * it } / err.size),
                100.0 * model.sum() / real.sum() - 100.0))
        }

        // El ajuste no separa masa de Crr por si solo, pero el termino aero NO depende de la masa:
        // si al subir la masa el Crr ajustado vuelve al configurado, era la masa.
        for (rm in listOf(RIDER_MASS, RIDER_MASS + 5.0, RIDER_MASS + 8.0)) {
            val cal = FieldCalibrator()
            replay(ticks, rm, calibrator = cal)
            println("=== 20-sep: calibracion (masa declarada ${(rm + BIKE_MASS).toInt()} kg) ===")
            cal.result()?.let { printFit(it) } ?: println("  sin ajuste (muestras: ${cal.sampleCount()})")
        }
    }

    /**
     * Caracterizacion del cubo de LLANO y BAJADA, que es donde vive el residuo real (-22 % en las
     * dos marchas) una vez corregido el agrupamiento. Antes de proponer una causa hay que saber
     * COMO son esas muestras: si el deficit esta en velocidad alta (aero/viento), en aceleracion
     * (termino de inercia amortiguado) o en muestras pedaleando vs rodando.
     */
    @Test
    fun `20-sep anatomia del llano y la bajada`() {
        val ticks = load("ride-2026-09-20-mtb.csv")
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        val slopes = DoubleArray(ticks.size)
        val e = replay(ticks, 85.0 - BIKE_MASS, slopesOut = slopes)
        val model = idx.map { e[it] }

        for ((lo, hi, lbl) in listOf(
            Triple(-99.0, -2.0, "bajada"), Triple(-2.0, 2.0, "llano"),
            Triple(2.0, 6.0, "sub2-6"), Triple(6.0, 99.0, "sub>6"),
        )) {
            val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
            if (sel.size < 30) continue
            val ped = sel.filter { (ticks[idx[it]].cadence ?: 0.0) > 0 }
            val coast = sel.filter { (ticks[idx[it]].cadence ?: 0.0) <= 0 }
            fun kj(l: List<Int>, f: (Int) -> Double) = l.sumOf { f(it) } / 1000.0
            println("=== %s  n=%d ===".format(lbl, sel.size))
            println("  v media=%.1f km/h  deficit total=%+.1f kJ".format(
                sel.map { (ticks[idx[it]].speed ?: 0.0) }.average() * 3.6,
                kj(sel) { model[it] } - kj(sel) { real[it] }))
            println("  PEDALEANDO n=%5d  real=%6.1f kJ  est=%6.1f kJ  -> %+6.1f %%  (%+.1f kJ)".format(
                ped.size, kj(ped) { real[it] }, kj(ped) { model[it] },
                100.0 * kj(ped) { model[it] } / kj(ped) { real[it] } - 100.0,
                kj(ped) { model[it] } - kj(ped) { real[it] }))
            if (coast.isNotEmpty() && kj(coast) { real[it] } > 0.05)
                println("  RODANDO   n=%5d  real=%6.1f kJ  est=%6.1f kJ  -> %+6.1f %%  (%+.1f kJ)".format(
                    coast.size, kj(coast) { real[it] }, kj(coast) { model[it] },
                    100.0 * kj(coast) { model[it] } / kj(coast) { real[it] } - 100.0,
                    kj(coast) { model[it] } - kj(coast) { real[it] }))
            // reparto del deficit PEDALEANDO por banda de velocidad: aero crece con v^3
            for ((vlo, vhi) in listOf(0.0 to 3.0, 3.0 to 5.0, 5.0 to 7.0, 7.0 to 99.0)) {
                val b = ped.filter { (ticks[idx[it]].speed ?: 0.0).let { v -> v >= vlo && v < vhi } }
                if (b.size < 20) continue
                println("      %4.1f-%4.1f km/h n=%5d real=%6.1f est=%6.1f -> %+6.1f %% (%+.1f kJ)".format(
                    vlo * 3.6, vhi * 3.6, b.size, kj(b) { real[it] }, kj(b) { model[it] },
                    100.0 * kj(b) { model[it] } / kj(b) { real[it] } - 100.0,
                    kj(b) { model[it] } - kj(b) { real[it] }))
            }
        }

        // DISCRIMINANTE. El deficit decrece con la velocidad, asi que NO es aero/viento/CdA (esos
        // crecen con v^3). La hipotesis alternativa es el termino de INERCIA: el modelo de Martin
        // es estacionario y su aceleracion pasa por un EMA(0,3) con clamp a +-2 m/s2, asi que las
        // arrancadas repetidas de terreno roto se suavizan. Si el deficit vive en las muestras que
        // ACELERAN, es eso (y no hay coeficiente que lo arregle).
        // Volcado para cruzar la pendiente USADA con la superficie OSM real de cada punto. La
        // marcha se rodo con la superficie viva MUERTA (preset GRAVEL en todo), asi que si los
        // tramos llanos son de otra clase que las subidas, ese es el mecanismo que produce esta
        // firma — y es justo lo que el fix de la superficie acaba de habilitar.
        java.io.File("build/slopes-20sep.csv").also { f ->
            f.parentFile.mkdirs()
            f.bufferedWriter().use { w ->
                w.write("i,slope,real,est,speed,cadence\n")
                idx.indices.forEach { k ->
                    val t = ticks[idx[k]]
                    // Locale.ROOT OBLIGATORIO: `"%.1f".format(x)` usa el locale por defecto y en
                    // es-ES escribe COMA decimal, que parte las columnas del CSV en silencio.
                    w.write("${idx[k]},${"%.3f".format(java.util.Locale.ROOT, slopes[idx[k]])}," +
                        "${real[k]},${"%.1f".format(java.util.Locale.ROOT, model[k])}," +
                        "${t.speed ?: 0.0},${t.cadence ?: 0.0}\n")
                }
            }
            println("volcado -> ${f.absolutePath} (${idx.size} filas)")
        }

        println("=== deficit por aceleracion instantanea (llano + bajada, pedaleando) ===")
        val flatIdx = idx.indices.filter { slopes[idx[it]] < 2.0 && (ticks[idx[it]].cadence ?: 0.0) > 0 }
        fun accelAt(k: Int): Double {
            val i0 = idx[k]
            if (i0 == 0) return 0.0
            val v1 = ticks[i0].speed ?: return 0.0
            val v0 = ticks[i0 - 1].speed ?: return 0.0
            val dt = (ticks[i0].tMs - ticks[i0 - 1].tMs) / 1000.0
            return if (dt <= 0.0) 0.0 else (v1 - v0) / dt
        }
        for ((alo, ahi, lbl) in listOf(
            Triple(-9.0, -0.3, "frenando  a < -0,3"), Triple(-0.3, 0.3, "estable   |a| < 0,3"),
            Triple(0.3, 0.8, "acelera   0,3-0,8"), Triple(0.8, 9.0, "acelera   a > 0,8"),
        )) {
            val b = flatIdx.filter { accelAt(it).let { a -> a >= alo && a < ahi } }
            if (b.size < 20) continue
            val rk = b.sumOf { real[it] } / 1000.0
            val mk = b.sumOf { model[it] } / 1000.0
            println("  %-20s n=%5d  real=%6.1f kJ  est=%6.1f kJ  -> %+6.1f %%  (%+.1f kJ)".format(
                lbl, b.size, rk, mk, 100.0 * mk / rk - 100.0, mk - rk))
        }
    }

    /**
     * Tercera hipotesis para el residuo de llano, tras caer cadencia (r=+0,002) y rugosidad
     * (r=-0,188, signo invertido): ATENUACION DE PENDIENTE en terreno ondulado. El cubo
     * -2..+2 % es donde viven los toboganes. La cadena de pendiente suaviza, y como la velocidad
     * CORRELACIONA con la pendiente (mas lento arriba, mas rapido abajo), atenuar theta mientras v
     * varia no se cancela: m*g*v*sin(theta) pierde energia de forma asimetrica. En una subida
     * sostenida el suavizado sigue bien la pendiente, por eso alli no falla.
     *
     * Si la hipotesis vale, el deficit del cubo llano debe MOVERSE al cambiar la cadena de
     * pendiente. Si es insensible, queda descartada igual que las otras dos.
     */
    @Test
    fun `20-sep el cubo llano frente a la cadena de pendiente`() {
        val ticks = load("ride-2026-09-20-mtb.csv")
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        println("=== llano (-2..2 %) por cadena de pendiente, 85 kg, solo pedaleando ===")
        // CERRADA el 2026-12-27: al acortar el EMA del deriver a 1 s y derivTau a 1,5 s, L4/t500 pasa a ser
        // PEOR que produccion (20-sep 55,0 vs 48,5 W; 06-sep 54,5 vs 49,8 W). Lo de abajo es historico.
        // SEGUNDO FIXTURE para la decision pendiente de `mem:estimator-error-is-grade-lag`: sobre
        // el 06-sep, L=4/tau=500 puntuaba mejor que el L=2/tau=1000 de produccion (RMSE 52,3 vs
        // 58,8) y quedo anotado como "confirmar con un segundo fixture antes de tocar". Esta es la
        // confirmacion y sale A FAVOR: 51,6 vs 57,0 W (-9,5 %), r(1s) 0,886 vs 0,853, r(30s) 0,987
        // vs 0,978. Las dos marchas, con perfiles de terreno distintos, eligen el mismo ajuste.
        // MATIZ: en ENERGIA del cubo llano el candidato es algo PEOR (-28,0 % vs -22,5 %), asi que
        // mejora el instante y empeora un poco el agregado de ese cubo. Siguen siendo el mismo
        // ciclista, la misma bici y la misma zona: no son marchas independientes.
        run {
            val r30 = { v: List<Double> -> (29 until v.size).map { i -> v.subList(i - 29, i + 1).average() } }
            println("=== 20-sep: sintonia del lead (decision cerrada) ===")
            for ((lbl, lead, tau) in listOf(
                Triple("produccion L2 t1000", 2.0, 1_000.0),
                Triple("candidato  L4 t500", 4.0, 500.0),
            )) {
                val e = replay(ticks, 85.0 - BIKE_MASS, leadSeconds = lead, tauMs = tau)
                val model = idx.map { e[it] }
                val err = real.indices.map { model[it] - real[it] }
                println("  %-22s RMSE=%5.1f W  r(1s)=%.3f  r(30s)=%.3f".format(
                    lbl, sqrt(err.sumOf { it * it } / err.size),
                    corr(real, model), corr(r30(real), r30(model))))
            }
        }

        // Y la pregunta que importa: el candidato, ¿arregla llano y bajada o solo el instante?
        println("=== 20-sep: terreno, produccion vs candidato (85 kg) ===")
        for ((lbl, lead, tau) in listOf(
            Triple("produccion L2 t1000", 2.0, 1_000.0),
            Triple("candidato  L4 t500", 4.0, 500.0),
        )) {
            val slopes = DoubleArray(ticks.size)
            val e = replay(ticks, 85.0 - BIKE_MASS, leadSeconds = lead, tauMs = tau, slopesOut = slopes)
            val model = idx.map { e[it] }
            print("  %-22s total %+5.1f %% |".format(lbl, 100.0 * model.sum() / real.sum() - 100.0))
            for ((lo, hi, t) in listOf(
                Triple(-99.0, -2.0, "bajada"), Triple(-2.0, 2.0, "llano"),
                Triple(2.0, 6.0, "sub2-6"), Triple(6.0, 99.0, "sub>6"),
            )) {
                val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
                if (sel.size < 30) continue
                val rk = sel.sumOf { real[it] }; val mk = sel.sumOf { model[it] }
                print("  %s %+.1f %%".format(t, 100.0 * mk / rk - 100.0))
            }
            println()
        }

        data class Arm(val lbl: String, val src: GradeSrc, val lead: Double?, val tau: Double?)
        for (a in listOf(
            Arm("altitud prod (L2 t1000)", GradeSrc.ALTITUDE, null, null),
            Arm("altitud L4 t500", GradeSrc.ALTITUDE, 4.0, 500.0),
            Arm("altitud SIN lead t1", GradeSrc.ALTITUDE, 0.0, 1.0),
            Arm("karoo + lead", GradeSrc.KAROO_LEAD, null, null),
            Arm("legacy", GradeSrc.LEGACY, null, null),
        )) {
            val slopes = DoubleArray(ticks.size)
            val e = replay(ticks, 85.0 - BIKE_MASS, a.src, leadSeconds = a.lead, tauMs = a.tau,
                slopesOut = slopes)
            val model = idx.map { e[it] }
            val sel = idx.indices.filter {
                slopes[idx[it]] < 2.0 && (ticks[idx[it]].cadence ?: 0.0) > 0
            }
            val rk = sel.sumOf { real[it] } / 1000.0
            val mk = sel.sumOf { model[it] } / 1000.0
            val tot = 100.0 * model.sum() / real.sum() - 100.0
            println("  %-26s n=%4d  real=%5.1f kJ  est=%5.1f kJ  -> %+6.1f %%   (marcha entera %+5.1f %%)".format(
                a.lbl, sel.size, rk, mk, 100.0 * mk / rk - 100.0, tot))
        }
    }

    /**
     * TERCER fixture, y el que faltaba: 2026-08-19, 80,7 km con solo 715 m (0,9 % medio) y
     * **62,7 % de las muestras en llano**, frente al 8 % de las dos marchas de MTB. Aqui el cubo
     * que concentra el residuo deja de ser marginal y pasa a ser la señal principal, que es la
     * condicion que `mem:bias-lives-in-flat-and-descent` ponia para poder atacarlo.
     *
     * RESULTADO: el deficit de llano NO se reproduce. A 82 kg el llano da **+4,0 %** (10.465
     * muestras, 1.262 kJ — el cubo dominante), no el -21 % del 20-sep. Total +0,9 %, RMSE 46,5 W,
     * el mejor de los tres fixtures. Conclusion: el -21 % del 20-sep es del TERRENO MTB, no de la
     * pendiente llana, y la explicacion "estructural, el modelo no puede ver la potencia en llano"
     * queda RETIRADA.
     *
     * Sobre la bici: se replica con los coeficientes de "Spark" (la unica configurada). Que salga
     * +0,9 % es a la vez el resultado y la verificacion — con una bici de carretera real, unos
     * coeficientes de MTB knobby a 1,4 bar habrian sobrestimado muchisimo, no quedado en +1 %.
     */
    @Test
    fun `19-ago la marcha llana pone a prueba el residuo`() {
        val ticks = load("ride-2026-08-19-road.csv")
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        println("=== 19-ago: 80,7 km / 715 m, 62,7 %% llano ===")
        for (total in listOf(82.0, 85.0)) {
            val slopes = DoubleArray(ticks.size)
            val e = replay(ticks, total - BIKE_MASS, slopesOut = slopes)
            val model = idx.map { e[it] }
            val err = real.indices.map { model[it] - real[it] }
            println("  --- masa %.0f kg: trabajo %+.1f %%  sesgo %+.1f W  RMSE %.1f W  r(1s)=%.3f".format(
                total, 100.0 * model.sum() / real.sum() - 100.0, err.average(),
                sqrt(err.sumOf { it * it } / err.size), corr(real, model)))
            for ((lo, hi, lbl) in listOf(
                Triple(-99.0, -2.0, "bajada"), Triple(-2.0, 2.0, "llano"),
                Triple(2.0, 6.0, "sub2-6"), Triple(6.0, 99.0, "sub>6"),
            )) {
                val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
                if (sel.size < 30) continue
                val rk = sel.sumOf { real[it] } / 1000.0
                val mk = sel.sumOf { model[it] } / 1000.0
                println("      %-8s n=%5d  real=%6.1f kJ  est=%6.1f kJ  -> %+6.1f %%".format(
                    lbl, sel.size, rk, mk, 100.0 * mk / rk - 100.0))
            }
        }
    }

    /**
     * CUARTO fixture, el primero con la superficie VIVA funcionando (2026-09-24, MTB 17,4 km /
     * 570 m): la columna `surface` es la superficie efectiva que usó el motor, sacada del log.
     *
     * Barrido del NIVEL de rodadura. Se hizo con el asfalto en 0,75x el Crr base (estándar 1,24x y
     * grava 1,40x el asfalto, proporciones de la literatura; Meyer et al. 2016 da 1,20x y 1,50x).
     * De aquí salió el asfalto 0,95 que producción tiene EN PRUEBA (ver KarooSurface), así que
     * ahora "produccion" ya es 0,95 y el brazo "asfalto 0,75" conserva la referencia anterior. Los
     * otros tres fixtures se ruedan con el preset GRAVEL (sin superficie viva), así que solo les
     * afectan los brazos que tocan GRAVEL.
     */
    @Test
    fun `barrido del nivel de rodadura por superficie`() {
        data class Arm(val lbl: String, val f: Map<KarooSurface, Double>)
        val prod = KarooSurface.entries.associateWith { it.factor }
        fun asph(v: Double) = prod + (KarooSurface.ASPHALT to v)
        fun scaled(k: Double) = prod.mapValues { it.value * k }
        val arms = listOf(
            Arm("produccion", prod),
            Arm("asfalto 0,75", asph(0.75)),   // valor anterior a la prueba de campo
            Arm("asfalto 0,85", asph(0.85)),
            Arm("asfalto 1,05", asph(1.05)),
            Arm("todo x1,10", scaled(1.10)),
            Arm("todo x1,20", scaled(1.20)),
        )
        for (fx in listOf(
            "ride-2026-09-24-mtb.csv", "ride-2026-09-20-mtb.csv",
            "ride-2026-09-06-mtb.csv", "ride-2026-08-19-road.csv", "19-ago como ASFALTO",
        )) {
            // SUPUESTO: la marcha de carretera del 19-ago, con la superficie viva, habria salido
            // casi entera ASPHALT. Sin log de superficie de ese dia, se fuerza en todos los ticks.
            val ticks = if (fx.startsWith("19-ago")) load("ride-2026-08-19-road.csv")
                .map { it.copy(surface = KarooSurface.ASPHALT) } else load(fx)
            val idx = ticks.indices.filter { ticks[it].realW != null }
            val real = idx.map { ticks[it].realW!! }
            println("=== $fx (85 kg) ===")
            for (a in arms) {
                val slopes = DoubleArray(ticks.size)
                val e = replay(ticks, 85.0 - BIKE_MASS, slopesOut = slopes, surfaceFactor = { a.f.getValue(it) })
                val model = idx.map { e[it] }
                val err = real.indices.map { model[it] - real[it] }
                print("  %-14s total %+5.1f %%  RMSE %5.1f |".format(
                    a.lbl, 100.0 * model.sum() / real.sum() - 100.0, sqrt(err.sumOf { it * it } / err.size)))
                for ((lo, hi, t) in listOf(
                    Triple(-99.0, -2.0, "bajada"), Triple(-2.0, 2.0, "llano"),
                    Triple(2.0, 6.0, "sub2-6"), Triple(6.0, 99.0, "sub>6"),
                )) {
                    val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
                    if (sel.size < 30) continue
                    print("  %s %+6.1f %%".format(t, 100.0 * sel.sumOf { model[it] } / sel.sumOf { real[it] } - 100.0))
                }
                println()
            }
        }
    }

    /** Pendiente "oráculo": altitud centrada ±[w] s (no causal: mira al futuro). Cota superior de lo
     *  que una pendiente sin retraso aportaría; NO es implementable tal cual en producción. */
    private fun oracleSlope(ticks: List<Tick>, w: Int): DoubleArray {
        val dist = DoubleArray(ticks.size).also { a -> for (i in 1 until a.size) a[i] = a[i - 1] + (ticks[i].speed ?: 0.0) }
        return DoubleArray(ticks.size) { i ->
            val a = maxOf(0, i - w); val b = minOf(ticks.size - 1, i + w)
            val d = dist[b] - dist[a]; val ea = ticks[a].alt; val eb = ticks[b].alt
            if (d > 2.0 * w && ea != null && eb != null) 100.0 * (eb - ea) / d else Double.NaN
        }
    }

    private fun terrainLine(lbl: String, ticks: List<Tick>, e: DoubleArray, slopes: DoubleArray) {
        val idx = ticks.indices.filter { ticks[it].realW != null }
        val real = idx.map { ticks[it].realW!! }
        val model = idx.map { e[it] }
        val err = real.indices.map { model[it] - real[it] }
        print("  %-24s total %+5.1f %%  RMSE %5.1f |".format(
            lbl, 100.0 * model.sum() / real.sum() - 100.0, sqrt(err.sumOf { it * it } / err.size)))
        for ((lo, hi, t) in listOf(
            Triple(-99.0, -2.0, "bajada"), Triple(-2.0, 2.0, "llano"),
            Triple(2.0, 6.0, "sub2-6"), Triple(6.0, 99.0, "sub>6"),
        )) {
            val sel = idx.indices.filter { slopes[idx[it]] >= lo && slopes[idx[it]] < hi }
            if (sel.size < 30) continue
            print("  %s %+6.1f %% (%4.0f kJ)".format(t,
                100.0 * sel.sumOf { model[it] } / sel.sumOf { real[it] } - 100.0, sel.sumOf { real[it] } / 1000))
        }
        println()
    }

    /**
     * Marcha MTB del 2026-12-06 (12,7 km / 327 m, v3.1.0, superficie viva, ruta cargada a ratos).
     * Viento/temperatura/presión y superficie salen del log de diagnóstico del propio dispositivo
     * (lo que consumió el motor), no de una reconstrucción. Masa declarada 84,5 kg (bici 16 + 68,5).
     */
    @Test
    fun `06-dic replay frente al dispositivo`() = deviceVsReplay("ride-2026-12-06-mtb.csv")

    /** MTB 2026-11-15, misma bici y masa; ruta en el 67 % de las muestras. */
    @Test
    fun `15-nov replay frente al dispositivo`() = deviceVsReplay("ride-2026-11-15-mtb.csv")

    private fun deviceVsReplay(fixture: String) {
        val ticks = load(fixture)
        val rider = 84.5 - BIKE_MASS
        println("=== $fixture: medidor vs dispositivo vs replay (84,5 kg) ===")
        val devSlope = DoubleArray(ticks.size) { ticks[it].deviceSlopePct ?: Double.NaN }
        val devEst = DoubleArray(ticks.size) { ticks[it].deviceEstW ?: 0.0 }
        val devSlopeFilled = DoubleArray(ticks.size).also { a ->
            var last = 0.0; for (i in a.indices) { ticks[i].deviceSlopePct?.let { last = it }; a[i] = last }
        }
        terrainLine("dispositivo (FIT)", ticks, devEst, devSlopeFilled)
        val s1 = DoubleArray(ticks.size)
        val r1 = replay(ticks, rider, slopesOut = s1)
        terrainLine("replay altitud", ticks, r1, s1)
        val s2 = DoubleArray(ticks.size)
        val r2 = replay(ticks, rider, slopesOut = s2, slopeIn = devSlope)
        terrainLine("replay pendiente disp.", ticks, r2, s2)
        val idx = ticks.indices.filter { ticks[it].realW != null && ticks[it].deviceEstW != null }
        println("  corr(replay altitud, dispositivo) = %.3f".format(corr(idx.map { r1[it] }, idx.map { devEst[it] })))
        println("  corr(replay pend. disp., dispositivo) = %.3f".format(corr(idx.map { r2[it] }, idx.map { devEst[it] })))
        // ¿Empeora la pendiente de RUTA? Mismas muestras, separadas por la fuente que usó el dispositivo.
        println("  por fuente de pendiente del dispositivo (solo en movimiento, v>1 m/s):")
        for (src in listOf("route", "alt", "karoo")) {
            val sel = idx.filter { ticks[it].deviceSlopeSrc == src && (ticks[it].speed ?: 0.0) > 1.0 }
            if (sel.size < 30) continue
            val real = sel.map { ticks[it].realW!! }
            fun stat(m: List<Double>) = "%+5.1f %% RMSE %5.1f".format(100.0 * m.sum() / real.sum() - 100.0,
                sqrt(real.indices.sumOf { (m[it] - real[it]).pow(2) } / real.size))
            println("    %-6s n=%4d real %5.1f W | dispositivo %s | replay altitud %s".format(
                src, sel.size, real.average(), stat(sel.map { devEst[it] }), stat(sel.map { r1[it] })))
        }
        // Comparación PAREADA: mismas muestras para los tres, agrupadas por una pendiente NEUTRAL
        // (altitud centrada ±5 s, no causal, que no usa ningún brazo). Agrupar cada brazo por su
        // propia pendiente compara muestras distintas (revisión adversarial 2026-12-07).
        val dist = DoubleArray(ticks.size).also { a -> for (i in 1 until a.size) a[i] = a[i - 1] + (ticks[i].speed ?: 0.0) }
        val neutral = DoubleArray(ticks.size) { i ->
            val a = maxOf(0, i - 5); val b = minOf(ticks.size - 1, i + 5)
            val d = dist[b] - dist[a]; val ea = ticks[a].alt; val eb = ticks[b].alt
            if (d > 8.0 && ea != null && eb != null) 100.0 * (eb - ea) / d else Double.NaN
        }
        println("  PAREADO por pendiente neutral, solo ticks src=route en movimiento:")
        for ((lo, hi, t) in listOf(Triple(-99.0, -2.0, "bajada"), Triple(-2.0, 2.0, "llano"),
                Triple(2.0, 6.0, "sub2-6"), Triple(6.0, 99.0, "sub>6"))) {
            val sel = idx.filter { ticks[it].deviceSlopeSrc == "route" && (ticks[it].speed ?: 0.0) > 1.0 &&
                neutral[it] >= lo && neutral[it] < hi }
            if (sel.size < 30) continue
            val real = sel.map { ticks[it].realW!! }
            fun stat(m: List<Double>) = "%+6.1f %% RMSE %5.1f".format(100.0 * m.sum() / real.sum() - 100.0,
                sqrt(real.indices.sumOf { (m[it] - real[it]).pow(2) } / real.size))
            println("    %-7s n=%4d real %5.1f kJ | ruta(disp.) %s | altitud(replay) %s".format(
                t, sel.size, real.sum() / 1000, stat(sel.map { devEst[it] }), stat(sel.map { r1[it] })))
        }
        // Dentro de los tramos con ruta: ¿la pendiente de ruta se parece a la de altitud?
        val rs = idx.filter { ticks[it].deviceSlopeSrc == "route" && (ticks[it].speed ?: 0.0) > 1.0 }
        val diff = rs.map { devSlopeFilled[it] - s1[it] }
        println("    ruta - altitud: media %+.2f pp, RMSE %.2f pp, corr %.2f".format(diff.average(),
            sqrt(diff.sumOf { it * it } / diff.size), corr(rs.map { devSlopeFilled[it] }, rs.map { s1[it] })))
    }

    /** Palancas sin histórico, puntuadas en TODOS los fixtures (n=1 ya nos engañó varias veces). */
    @Test
    fun `palancas para llano y bajada en todos los fixtures`() {
        data class Arm(val lbl: String, val clamp: Boolean = false, val lead: Double? = null,
                       val tau: Double? = null, val gravel: Double? = null,
                       val floor: Double = 0.0, val offroad: Boolean = false, val oracle: Int = 0,
                       val decelF: Double = 1.0, val delay: Int = 0)
        val arms = listOf(
            Arm("produccion"),
            Arm("sin suelo (3.1.0)", floor = -1.0),
            Arm("decel>=0 pedaleando", clamp = true),
            Arm("lead 3 s", lead = 3.0),
            Arm("lead 4 s tau 500", lead = 4.0, tau = 500.0),
            Arm("grava x1,25 (ref)", gravel = 1.25),
            Arm("decel>=0 + lead 3", clamp = true, lead = 3.0),
            Arm("decel x0,5 pedaleando", decelF = 0.5),
            Arm("decel x0,7 pedaleando", decelF = 0.7),
            Arm("oraculo +-2 s", oracle = 2),
            Arm("oraculo +-5 s", oracle = 5),
            // IMPLEMENTABLE: la ventana centrada ±2 s exige esperar 2 s, así que la salida se emite 2 s tarde.
            Arm("centrada +-2 s, emitida 2 s tarde", oracle = 2, delay = 2),
            Arm("centrada +-3 s, emitida 3 s tarde", oracle = 3, delay = 3),
            Arm("suelo 0,10 FTP (23 W)", floor = 0.10 * FTP),
            Arm("suelo 0,13 FTP (30 W)", floor = 0.13 * FTP),
            Arm("suelo 40 W pedaleando", floor = 40.0),
            Arm("suelo 60 W pedaleando", floor = 60.0),
            Arm("suelo 60 W fuera asfalto", floor = 60.0, offroad = true),
            Arm("suelo 80 W fuera asfalto", floor = 80.0, offroad = true),
        )
        for ((fx, total) in listOf(
            "ride-2026-12-06-mtb.csv" to 84.5, "ride-2026-11-15-mtb.csv" to 84.5, "ride-2026-09-24-mtb.csv" to 85.0,
            "ride-2026-09-20-mtb.csv" to 85.0, "ride-2026-09-06-mtb.csv" to 85.0,
            "ride-2026-08-19-road.csv" to 85.0,
        )) {
            val ticks = load(fx)
            println("=== $fx ($total kg) — cubos FIJOS por la pendiente de producción ===")
            // Todos los brazos se agrupan con la MISMA máscara (la pendiente de producción): agrupar
            // cada brazo por su propia pendiente cambia qué muestras caen en "llano" (revisión Codex).
            val prodSlopes = DoubleArray(ticks.size).also { replay(ticks, total - BIKE_MASS, slopesOut = it) }
            for (a in arms) {
                val slopes = DoubleArray(ticks.size)
                val e0 = replay(ticks, total - BIKE_MASS, slopesOut = slopes, clampDecelWhilePedaling = a.clamp,
                    leadSeconds = a.lead, tauMs = a.tau, pedalFloorW = a.floor, floorOffroadOnly = a.offroad,
                    slopeIn = if (a.oracle > 0) oracleSlope(ticks, a.oracle) else null,
                    decelFactorWhilePedaling = a.decelF,
                    surfaceFactor = { if (it == KarooSurface.GRAVEL && a.gravel != null) a.gravel else it.factor })
                // Retraso de emisión: el valor calculado para t sale en t+delay (FIT y pantalla son en vivo).
                val e = DoubleArray(e0.size) { i -> if (i >= a.delay) e0[i - a.delay] else 0.0 }
                terrainLine(a.lbl, ticks, e, prodSlopes)
                if (a.lbl == "produccion") java.io.File("build/replay-$fx").printWriter().use { w ->
                    w.println("est_w,slope_pct")
                    for (i in ticks.indices) w.println("%.2f,%.3f".format(java.util.Locale.ROOT, e[i], slopes[i]))
                }
            }
        }
    }

    /**
     * Desfase de la estimación: el desplazamiento que minimiza el RMSE contra el medidor. La mayor parte lo
     * ponen nuestros filtros (con la pendiente centrada, sin retardo, baja a 0-1 s). El tope de RMSE del
     * 06-sep vigila ALT_GRADE_DERIV_TAU_MS, que el desfase en segundos enteros no distingue (3000 → 51,6 W).
     */
    @Test
    fun `el desfase con el medidor no pasa de 2 s en ninguna marcha`() {
        for (fx in listOf(
            "ride-2026-12-06-mtb.csv", "ride-2026-11-15-mtb.csv", "ride-2026-09-24-mtb.csv",
            "ride-2026-09-20-mtb.csv", "ride-2026-09-06-mtb.csv", "ride-2026-08-19-road.csv",
        )) {
            val ticks = load(fx)
            val e = replay(ticks, 84.5 - BIKE_MASS)
            fun rmse(lag: Int): Double {
                val se = ticks.indices.filter {
                    ticks[it].realW != null && (ticks[it].speed ?: 0.0) > 1.0 &&
                        it + lag in ticks.indices && ticks[it + lag].tMs - ticks[it].tMs == lag * 1000L
                }.map { (e[it + lag] - ticks[it].realW!!).pow(2) }
                return sqrt(se.average())
            }
            val best = (-3..8).minByOrNull { rmse(it) }!!
            println("  %-26s desfase=%d s  RMSE=%.1f W (alineada %.1f)".format(fx, best, rmse(0), rmse(best)))
            assert(best in 0..2) { "$fx: desfase de $best s" }
            if ("09-06" in fx) assert(rmse(0) < 50.7) { "$fx: RMSE ${rmse(0)} W" }
        }
    }
}
