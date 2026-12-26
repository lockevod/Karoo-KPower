package com.enderthor.kpower.vdevice

import android.content.Context
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.RideState
import io.hammerhead.karooext.models.StreamState
import io.hammerhead.karooext.models.UserProfile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.enderthor.kpower.data.ConfigData
import com.enderthor.kpower.data.RealKarooValues
import com.enderthor.kpower.data.previewConfigData
import com.enderthor.kpower.data.bikeMassKg
import com.enderthor.kpower.data.GpsCoordinates
import com.enderthor.kpower.data.KarooSurface
import com.enderthor.kpower.data.SURFACE_MAX_AGE_MS
import com.enderthor.kpower.data.SURFACE_MIN_INTERVAL_MS
import com.enderthor.kpower.data.SURFACE_MIN_MOVE_M
import com.enderthor.kpower.surface.SurfaceConditionReader
import com.enderthor.kpower.surface.effectiveSurface
import com.enderthor.kpower.extension.*
import timber.log.Timber
import kotlin.time.Duration.Companion.seconds

/** The Karoo's internal temperature sensor reads several °C above ambient (it sits inside the warm
 *  device); subtract this when using it as the air-density fallback so density isn't underestimated.
 *  Mid-range of the observed +3..+8 °C bias. Only applied when real weather temperature is absent. */
private const val KAROO_TEMP_SENSOR_BIAS_C = 5.0

/** Fallback rider mass (kg) when the Karoo UserProfile can't be read at pipeline start. */
private const val DEFAULT_USER_MASS_KG = 75.0

/** Max time to hold the last grade across a stream dropout before falling back to flat (0%). */
private const val GRADE_MAX_HOLD_MS = 60_000L

/**
 * Below this GPS speed (m/s ≈ 2.9 km/h) the rider isn't producing estimable cycling power, so the
 * estimate is forced to 0. Without this, GPS speed NOISE while stationary (e.g. the Karoo sitting on a
 * table indoors with no fix) drives the acceleration term and shows a phantom few watts that fluctuate
 * 0–9 W. A real cyclist is never below this while pedalling, so it can't suppress a genuine effort.
 */
private const val MIN_SPEED_FOR_POWER_MS = 0.8

/**
 * Speed must stay above [MIN_SPEED_FOR_POWER_MS] for this many consecutive 1 Hz ticks before the rider
 * counts as "moving". A single GPS speed spike (indoor noise) is one tick, so it never crosses this and
 * can't produce a phantom watt; sustained real riding crosses it in ~2 s. Used BOTH as the estimate gate
 * and — when there is NO cadence sensor — as the "is pedalling" proxy so the rider's "only calculate when
 * pedalling" toggle is honoured (instead of forcing power on just because cadence is absent).
 */
private const val MIN_MOVING_TICKS = 2

private data class EngineEnvAndConfig(
    val values: RealKarooValues,
    val configs: List<ConfigData>,
    val weatherTempC: Double?,
    val weatherPressureHpa: Double?,
    val karooTemp: StreamState,
)

class PowerEstimationEngine(
    private val karooSystem: KarooSystemService,
    private val context: Context,
    private val scope: CoroutineScope,
    private val activeProfileIdFlow: kotlinx.coroutines.flow.StateFlow<String?>,
    /** Shared, CONFLATED `OnLocationChanged` stream owned by the service — see `sharedLocation` in
     *  KpowerExtension. Required, not defaulted: the engine opening its own was one of three
     *  duplicate host consumers for the same GPS fix, and a default would let that come back
     *  silently. The conflation matters here — this engine is the SLOW consumer (the surface
     *  classifier reads a mapfile), so it must be free to skip stale fixes. */
    private val location: kotlinx.coroutines.flow.Flow<io.hammerhead.karooext.models.OnLocationChanged>,
) {
    private val _instantW = MutableStateFlow(Double.NaN)
    private val _power3sW = MutableStateFlow(Double.NaN)
    private val _npW = MutableStateFlow(Double.NaN)
    private val _avgW = MutableStateFlow(Double.NaN)
    private val _hasSample = MutableStateFlow(false)

    val instantW: StateFlow<Double> = _instantW.asStateFlow()
    val power3sW: StateFlow<Double> = _power3sW.asStateFlow()
    val npW: StateFlow<Double> = _npW.asStateFlow()
    val avgW: StateFlow<Double> = _avgW.asStateFlow()
    val hasSample: StateFlow<Boolean> = _hasSample.asStateFlow()

    private val _estimateIsPrimary = MutableStateFlow(false)
    /** True while KPower's virtual device has >=1 live connection (the Karoo binds it as the
     *  active power source). Keyed by connection TOKEN (not a raw counter): add/remove are
     *  idempotent and balanced by identity, so an overlapping connect/disconnect (rebind) or a
     *  repeated connect can't desync a count the way a +1/-1 counter could. */
    val estimateIsPrimary: StateFlow<Boolean> = _estimateIsPrimary.asStateFlow()
    private val virtualDeviceTokens = HashSet<Any>()
    @Synchronized fun setVirtualDeviceConnected(token: Any, connected: Boolean) {
        if (connected) virtualDeviceTokens.add(token) else virtualDeviceTokens.remove(token)
        _estimateIsPrimary.value = virtualDeviceTokens.isNotEmpty()
    }

    // Fuente PRIMARIA de pendiente: derivada del stream de ALTITUD (fresco), no del `grade` del Karoo
    // (retrasado ~6 s). Validado sobre FIT: corr 0,60→0,82, retardo 8→2 s — ver
    // docs/superpowers/specs/2026-07-12-estimator-grade-dynamics-design.md (Fase 1).
    // Sobre esa pendiente (ya fresca) aplica un lead ligero para afinar el residual. leadSeconds=2 fue
    // el óptimo con grade-de-altitud (con el grade retrasado del Karoo hacía falta 4).
    @Volatile private var lastGradeLogMs = 0L

    // Fase 2 (C): pendiente desde el perfil de elevación de la RUTA navegada — retardo ~0 y sin ruido de
    // altitud. Estado de ruta poblado por colectores aparte (OnNavigationState + DISTANCE_TO_DESTINATION),
    // leído en el tick. Sobre el grade de ruta solo un EMA corto (sin lead: la fuente ya es instantánea).
    @Volatile private var routeProfile: RouteElevationProfile? = null
    @Volatile private var routeDistanceM = 0.0
    @Volatile private var routeRejoinM: Double? = null

    /**
     * Memo for the decoded elevation profile, keyed by the encoded polyline string.
     *
     * OnNavigationState re-emits during a ride for reasons unrelated to the route itself (rejoinPolyline
     * / rejoinDistance change while the rider is off-route), and fromPolyline() is a full varint decode
     * into two boxing ArrayList<Double> plus two DoubleArray copies — thousands of temporary objects per
     * emission on a long route. The profile depends ONLY on the encoded string, so decode once per route
     * and re-evaluate the (cheap) axis/reversed gate below on every emission.
     *
     * ONE field holding both halves, not two: stopPipeline() cancels the collector WITHOUT joining it, so
     * a release()+acquire() (comparison toggle, virtual-device rebind) can briefly run two generations of
     * this collector at once. With a separate key and value, the dying one publishes the new key before
     * the new value and the fresh one can read "new key, previous route's profile" — which the axisOk
     * guard only catches when the two routes differ in length. A single immutable Pair is published
     * fully-constructed, so a reader either misses (and re-decodes, which is correct) or hits a
     * consistent pair.
     */
    @Volatile private var elevationMemo: Pair<String?, RouteElevationProfile?>? = null
    @Volatile private var distToDestM = Double.NaN
    @Volatile private var onRoute = false
    // maxDtMs corto: un hueco off-route real (>3 s) re-siembra el EMA con el grade de ruta fresco al
    // volver, en vez de mezclarlo con uno viejo de otra posición (revisión adversarial #2).
    // Last good grade %, held across stream dropouts, plus the re-seed decisions that go with it.

    /**
     * Estado por EJECUCIÓN del pipeline: filtros con memoria y contadores que sólo tienen sentido
     * dentro de una ejecución continua.
     *
     * Vive aquí, y no en campos del motor, a propósito. Antes eran campos que `stopPipeline`
     * reconstruía desde OTRO hilo, y eso no era linealizable: `cancel()` sólo SOLICITA la
     * cancelación, y el bloque `collect` no tiene puntos de suspensión, así que un tick ya en vuelo
     * seguía hasta el final DESPUÉS del reset — repoblando filtros recién creados, mezclando en un
     * mismo tick objetos de dos generaciones (cada acceso cargaba la referencia por separado) y
     * convirtiendo el `movingTicks = 0` del reset en 1 con un `++` que no es atómico.
     *
     * Como estado local, una generación cancelada se lleva sus objetos a la basura y la siguiente
     * arranca limpia por construcción: no hay reset que olvidar ni referencias que intercambiar.
     */
    private class PipelineState {
        val accelerationTracker = AccelerationTracker()
        val altitudeGradeDeriver = AltitudeGradeDeriver()
        // leadSeconds=2 fue el óptimo con grade-de-altitud (con el grade retrasado del Karoo hacía
        // falta 4). No tocar sin más de una marcha de evidencia.
        val gradeCompensator = GradeLeadCompensator(tauMs = 1_000.0, leadSeconds = 2.0)
        val routeGradeSmoother = GradeSmoother(tauMs = 1_000.0, maxDtMs = 3_000L)
        val gradeHold = GradeHold(maxHoldMs = GRADE_MAX_HOLD_MS)
        val cadenceGate = CadenceGate()
        var movingTicks = 0
        var lastGoodElevation = 0.0
        val gpsMotion = GpsMotion()
        @Volatile var lastCadenceMs = 0L
    }
    // ponytail: 0.0 here is a MEASUREMENT masquerading as "unknown" — with no elevation stream AND no
    // weather pressure, airDensity falls back to sea-level ISA and over-estimates aero ~25 % at 2000 m.
    // Seeding it from the weather response does NOT fix that: airDensity only reads elevation when
    // pressurePa is null, and pressurePa comes from the same response. A real fix needs an elevation
    // source that survives "no weather" — persist the last known elevation across rides.
    // Consecutive 1 Hz ticks with speed above MIN_SPEED_FOR_POWER_MS (debounces GPS speed spikes). Only
    // touched on the single estimate-collect coroutine.

    // Field calibration: derives Crr & CdA from the REAL meter vs the model, accumulated over a
    // comparison session. realPowerProvider is set by the extension (active meter's live power, NaN if none).
    private val fieldCalibrator = FieldCalibrator()
    @Volatile var realPowerProvider: (() -> Double)? = null

    /** Best fit (CdA + per-surface Crr with std errors) from the current session, or null if too few. */
    fun calibrationFit(): FieldCalibrator.Fit? = fieldCalibrator.result()

    /** Discard accumulated calibration samples (e.g. the active bike changed mid-ride). */
    fun resetCalibration() = fieldCalibrator.reset()
    private val surfaceReader by lazy { SurfaceConditionReader(context) }

    // Superficie + su timestamp en UN solo volatile: el lector empareja siempre valor y
    // tiempo del mismo instante (dos volatiles independientes podían leerse cruzados).
    @Volatile private var liveSurfaceSample: Pair<KarooSurface, Long>? = null
    @Volatile private var latestInstantW: Double = Double.NaN

    private val npCalc = NormalizedPowerCalculator()
    private val runningAvg = RunningAverage()
    // Encapsulates "reset only on a genuine new ride (Idle->Recording), freeze during pause" — see
    // RideResetGate. Only touched under the @Synchronized onRideState() below.
    private val resetGate = RideResetGate()
    @Volatile private var recording = false
    @Volatile private var pendingReset = false

    // Consumidores por TOKEN (no un contador): el dispositivo virtual usa su instancia
    // como token y el modo comparación un token fijo. Un Set hace acquire/release
    // idempotentes — un doble release (p.ej. el host cancela un emitter dos veces) no
    // puede desbalancear el contador y parar el motor mientras otro consumidor lo usa.
    // Map, no Set, solo para poder ETIQUETAR al titular: el 2026-09-12 el motor siguio calculando
    // pendiente cada 3 s durante 19 min 43 s DESPUES del stopFit, hasta que el SO mato el proceso,
    // y `PowerEstimationEngine: stop` no aparece en todo el log. El token de comparacion SI se
    // suelta al pasar a Idle, asi que quedaba otro titular vivo — y sin etiqueta no habia forma de
    // saber cual. Las etiquetas no cambian la semantica: sigue siendo idempotente por token.
    private val consumers = HashMap<Any, String>()
    private var engineJob: Job? = null
    private var pipelineJob: Job? = null
    private var metricJob: Job? = null

    @Synchronized fun acquire(token: Any, label: String = "?") {
        if (consumers.put(token, label) != null) return
        logConsumers("acquire", label)
        if (consumers.size == 1) startPipeline()
    }

    @Synchronized fun release(token: Any) {
        val label = consumers.remove(token) ?: return
        logConsumers("release", label)
        if (consumers.isEmpty()) stopPipeline()
    }

    /** Quien mantiene vivo el motor. Solo con el log de diagnostico activado. */
    private fun logConsumers(what: String, label: String) {
        if (!FileLogTree.enabled) return
        Timber.d(
            "PowerEstimationEngine: %s %s -> %d holder(s) %s",
            what, label, consumers.size, consumers.values.sorted(),
        )
    }

    /**
     * True while the estimator is actually in use (≥1 consumer: the paired virtual device and/or
     * comparison mode). When false the engine is dormant, so estimator-only background work (e.g. the
     * weather refresh) can be skipped — this is what makes a "dynamics only, no estimator" setup cost
     * nothing for estimation.
     */
    @Synchronized fun isActive(): Boolean = consumers.isNotEmpty()

    // Reset only on a genuine new ride (Idle->Recording); freeze (keep accumulating) across a pause —
    // an autopause resume must NOT wipe NP/avg/calibration. See RideResetGate.
    @Synchronized fun onRideState(state: RideState) {
        if (resetGate.onRideState(state)) resetSessionAccumulators()
        recording = resetGate.recording
    }

    // Resets only the published StateFlows (StateFlow.value is thread-safe). The
    // accumulator-object resets (ma3s/npCalc/runningAvg) are deferred to the metric
    // loop via pendingReset, so they run on the same thread that calls .add(...).
    private fun resetSessionAccumulators() {
        pendingReset = true
        _power3sW.value = Double.NaN
        _npW.value = Double.NaN
        _avgW.value = Double.NaN
        fieldCalibrator.reset()   // a new ride → a fresh calibration session
    }

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    private fun startPipeline() {
        if (pipelineJob != null) return
        Timber.d("PowerEstimationEngine: start")
        val job = SupervisorJob(scope.coroutineContext[Job])
        engineJob = job
        val engineScope = CoroutineScope(Dispatchers.IO + job)

        pipelineJob = engineScope.launch {
            // Estado propio de ESTA ejecución (ver PipelineState). Un stop/re-acquire crea otro.
            val st = PipelineState()
            // Bounded: if the UserProfile consumer never emits (service not bound / transient AIDL
            // failure) we must NOT hang the whole estimation pipeline forever — degrade to a default
            // mass (FTP 0 → config's own ftp is used) so the estimate still runs.
            val userProfile = withTimeoutOrNull(5_000) { karooSystem.consumerFlow<UserProfile>().first() }
            val userMass = userProfile?.weight?.toDouble() ?: DEFAULT_USER_MASS_KG
            val userFtp = userProfile?.ftp ?: 0

            val powerConfigFlow = context.loadPreferencesFlow()
                .catch { e ->
                    Timber.e(e, "Error loading power configs")
                    emit(previewConfigData)
                }
                .stateIn(engineScope, SharingStarted.Eagerly, previewConfigData)

            val weatherEnvFlow = context.streamCurrentWeatherData()
                .map { (it.current.temperature) to (it.current.surfacePressure) }
                .onStart { emit(null to null) }

            // Gate upstream of the subscription (same as useRouteSurface below): off by default, so the
            // host must not deliver a TEMPERATURE stream nobody reads. NotAvailable keeps combine alive.
            val karooTempFlow = combine(powerConfigFlow, activeProfileIdFlow) { cfgs, id ->
                com.enderthor.kpower.data.resolveActiveConfig(cfgs, id).useKarooTemp
            }
                .distinctUntilChanged()
                .flatMapLatest { on ->
                    if (on) karooSystem.streamDataMonitorFlow(DataType.Type.TEMPERATURE, noCheck = true)
                        .onStart { emit(StreamState.NotAvailable) }
                    else flowOf(StreamState.NotAvailable)
                }

            launch {
                try {
                    var lastLat = Double.NaN
                    var lastLon = Double.NaN
                    var lastMs = 0L
                    // The `useRouteSurface` gate lives UPSTREAM of the GPS subscription, not inside the
                    // collector: checked inside, a rider who turned route-surface OFF still paid the
                    // full 1 Hz location delivery all ride just to `return@collect`. flatMapLatest
                    // drops the subscription entirely while the toggle is off.
                    // NOTE: useRouteSurface DEFAULTS TO TRUE (ConfigData), so this only saves work for
                    // riders who opted out — it is not a saving on the default profile.
                    combine(powerConfigFlow, activeProfileIdFlow) { cfgs, id ->
                        com.enderthor.kpower.data.resolveActiveConfig(cfgs, id).useRouteSurface
                    }
                        .distinctUntilChanged()
                        .onEach { if (!it) liveSurfaceSample = null }
                        .flatMapLatest { on -> if (on) location.filter { it.orientation != null } else emptyFlow() }
                        .collect { loc ->
                            val now = System.currentTimeMillis()
                            val movedM = if (lastLat.isNaN()) Double.MAX_VALUE
                                else GpsCoordinates(lastLat, lastLon)
                                    .distanceTo(GpsCoordinates(loc.lat, loc.lng)) * 1000.0
                            if (movedM >= SURFACE_MIN_MOVE_M && now - lastMs >= SURFACE_MIN_INTERVAL_MS) {
                                val classified = surfaceReader.classifyAt(loc.lat, loc.lng)
                                // classifyAt is a BLOCKING mapfile read with no suspension point, so a
                                // generation cancelled while it ran (the rider turned route-surface off,
                                // or the pipeline stopped) still reaches this line and would republish a
                                // sample with a FRESH timestamp — after onEach already cleared it, and
                                // with no inner flow left to clear it again. Toggling back on within
                                // SURFACE_MAX_AGE_MS would then feed the calc a surface from wherever the
                                // rider was when the classification started. Same guard, same reason, as
                                // the ensureActive() in the estimate collector below.
                                currentCoroutineContext().ensureActive()
                                liveSurfaceSample = classified?.let { it to now }
                                if (FileLogTree.enabled) Timber.tag("SURFACE").d(
                                    "classifyAt(%.5f,%.5f) -> %s",
                                    loc.lat, loc.lng, classified?.name ?: "Unknown(->preset)"
                                )
                                lastLat = loc.lat; lastLon = loc.lng; lastMs = now
                            }
                        }
                } finally {
                    runCatching { surfaceReader.close() }
                }
            }

            // Fase 2 (C): ruta navegada. Decodifica el perfil de elevación al cambiar de ruta y mantiene el
            // estado (distancia total + rejoin). Idle / navegación a destino (sin ruta) → limpia el perfil.
            launch {
                karooSystem.consumerFlow<io.hammerhead.karooext.models.OnNavigationState>().collect { nav ->
                    when (val s = nav.state) {
                        is io.hammerhead.karooext.models.OnNavigationState.NavigationState.NavigatingRoute -> {
                            // Decode only when the route's elevation polyline actually changed (see
                            // elevationMemo): the host re-emits this event whenever the rejoin state
                            // moves, and re-decoding the whole profile each time was pure waste.
                            val encoded = s.routeElevationPolyline
                            val memo = elevationMemo
                            val decoded = if (memo != null && memo.first == encoded) memo.second
                                else RouteElevationProfile.fromPolyline(encoded)
                                    .also { elevationMemo = encoded to it }
                            // Guarda del eje de distancia: el perfil solo es fiable si su span de distancia
                            // (metros) casa con routeDistance. Si difiere mucho (eje normalizado/resampleado
                            // distinto), NO lo usamos → cae a la pendiente de altitud, no a potencia errónea.
                            val axisOk = decoded != null && s.routeDistance > 0.0 &&
                                kotlin.math.abs(decoded.totalDistanceM - s.routeDistance) <=
                                    maxOf(200.0, 0.1 * s.routeDistance)
                            // Ruta INVERTIDA: no podemos saber sin datos de campo si la polilínea de elevación
                            // viene en orden de marcha o de definición → desactivamos el grade de ruta (seguro;
                            // la altitud no depende de la orientación). Revisar cuando validemos en dispositivo.
                            routeProfile = if (axisOk && !s.reversed) decoded else null
                            routeDistanceM = s.routeDistance
                            routeRejoinM = s.rejoinDistance
                            if (FileLogTree.enabled && decoded != null && routeProfile == null)
                                Timber.tag("GRADE").d(
                                    "route profile dropped: axisOk=%b reversed=%b total=%.0f routeDist=%.0f",
                                    axisOk, s.reversed, decoded.totalDistanceM, s.routeDistance
                                )
                        }
                        // Navigation ended / no route: drop the memo too, so the decoded DoubleArrays
                        // aren't retained for the life of the engine after the route they belong to is
                        // gone. Re-entering the same route costs exactly one decode.
                        else -> { routeProfile = null; routeDistanceM = 0.0; routeRejoinM = null; elevationMemo = null }
                    }
                }
            }
            // Distancia al destino + on-route (por tick). Con routeDistance → distancia recorrida en ruta.
            launch {
                karooSystem.streamDataFlow(DataType.Type.DISTANCE_TO_DESTINATION).collect { st ->
                    if (st is StreamState.Streaming) {
                        val v = st.dataPoint.values
                        distToDestM = v[DataType.Field.DISTANCE_TO_DESTINATION] ?: Double.NaN
                        onRoute = (v[DataType.Field.ON_ROUTE] ?: 0.0) > 0.5
                    } else onRoute = false
                }
            }

            // Posición GPS avanzando = se mueve (ver GpsMotion). Solo con fix real (orientation != null):
            // la posición cacheada pre-fix no cuenta. NO usar la cadencia aquí: con el GPS perdido
            // (túnel, rodillo en casa) mantendría viva la última velocidad GPS → potencia fantasma.
            launch {
                location.filter { it.orientation != null }
                    .collect { st.gpsMotion.update(it.lat, it.lng, System.currentTimeMillis()) }
            }

            combine(
                karooSystem.speedStreamWithStaleness(
                    isMoving = { st.gpsMotion.isMoving(System.currentTimeMillis()) },
                ),
                karooSystem.streamDataMonitorFlow(DataType.Type.ELEVATION_GRADE),
                karooSystem.streamDataMonitorFlow(DataType.Type.PRESSURE_ELEVATION_CORRECTION),
                // noCheck skips the emit(initialState) path, so without a synthetic first emission this
                // is the only combine input with no initial value — the whole combine (and every est_*
                // output) would stall until the host sends the first cadence StreamState. NotAvailable is
                // the correct fallback: a non-Streaming cadence makes the estimator fall back to the
                // movement-based pedalling proxy below, which is right before the real stream arrives.
                karooSystem.streamDataMonitorFlow(DataType.Type.CADENCE, noCheck = true)
                    // Receipt time of a REAL emission (combine re-uses the cached value on every tick).
                    .onEach { if (it is StreamState.Streaming) st.lastCadenceMs = System.currentTimeMillis() }
                    .onStart { emit(StreamState.NotAvailable) },
                karooSystem.headwindFlow(context, location),
                powerConfigFlow,
                weatherEnvFlow,
                karooTempFlow,
            ) { streams: Array<*> ->
                val speed = streams[0] as StreamState
                val slope = streams[1] as StreamState
                val elevation = streams[2] as StreamState
                val cadence = streams[3] as StreamState
                val headwind = streams[4] as StreamState

                @Suppress("UNCHECKED_CAST")
                val configs = streams[5] as List<ConfigData>

                @Suppress("UNCHECKED_CAST")
                val env = streams[6] as Pair<Double?, Double?>
                val karooTemp = streams[7] as StreamState

                val karooValues = RealKarooValues(
                    speed = speed,
                    slope = slope,
                    elevation = elevation,
                    cadence = cadence,
                    headwind = headwind
                )
                EngineEnvAndConfig(karooValues, configs, env.first, env.second, karooTemp)
            }
                .sample(1.seconds)   // match the 1 Hz metric tick that reads latestInstantW (no rate skew)
                .collect { bundle ->
                    val configs = bundle.configs
                    val config = com.enderthor.kpower.data.resolveActiveConfig(configs, activeProfileIdFlow.value)
                    val nowMs = System.currentTimeMillis()
                    val speedMs = bundle.values.speed.getValueOrDefault()
                    // "Moving" = speed sustained above the gate for >= MIN_MOVING_TICKS ticks, so a 1-tick
                    // GPS noise spike never counts. ONLY update on a FRESH speed sample: a stream dropout
                    // (tunnel/GPS gap, where getValueOrDefault() returns 0.0) must HOLD the last state, not
                    // flap moving→false mid-effort. `moving` is used ONLY as the no-cadence pedalling proxy
                    // below (which still respects the force-power toggle) — it is NOT a hard output gate.
                    if (bundle.values.speed is StreamState.Streaming) {
                        if (speedMs >= MIN_SPEED_FOR_POWER_MS) { if (st.movingTicks < MIN_MOVING_TICKS) st.movingTicks++ } else st.movingTicks = 0
                    }
                    val moving = st.movingTicks >= MIN_MOVING_TICKS
                    val acceleration = st.accelerationTracker.update(speedMs, nowMs)
                    // HOLD the last good grade/elevation across stream dropouts instead of treating a
                    // missing stream as 0 — a momentary grade dropout would otherwise read as 0% (flat)
                    // and collapse the gravity term mid-climb (and elevation→0 = sea-level air density).
                    val slopeStream = bundle.values.slope
                    val reseedForHold = st.gradeHold.update(
                        streaming = slopeStream is StreamState.Streaming,
                        streamValue = slopeStream.getValueOrDefault(),
                        nowMs = nowMs,
                    )
                    val lastGoodSlope = st.gradeHold.slopePercent
                    val elevStream = bundle.values.elevation
                    if (elevStream is StreamState.Streaming) st.lastGoodElevation = elevStream.getValueOrDefault()
                    val heldElevation = st.lastGoodElevation
                    // Prioridad de pendiente: ALTITUD > RUTA > grade del Karoo (ver selectGrade). El grade
                    // de ruta va por un EMA corto (sin lead); altitud/Karoo por el compensador con lead.
                    val altGrade = if (elevStream is StreamState.Streaming)
                        st.altitudeGradeDeriver.update(speedMs, heldElevation, nowMs) else null
                    val routePos = if (onRoute) RoutePositionTracker.distanceAlong(
                        routeDistanceM, distToDestM, onRoute, routeRejoinM
                    ) else null
                    // Reescala la posición (frame de routeDistance del Karoo) al eje del perfil: el guard
                    // solo garantiza que los totales casan ~±10%, así que sin reescalar la MISMA posición
                    // física caería en una fracción distinta del perfil → grade en el punto equivocado
                    // (revisión adversarial #1). Con reescala proporcional el grade se lee donde toca.
                    val routeGrade = if (routePos != null && routeDistanceM > 0.0) {
                        val prof = routeProfile
                        prof?.gradeAt(routePos * prof.totalDistanceM / routeDistanceM)
                    } else null
                    // Alimenta SIEMPRE el compensador (aunque usemos ruta) para que su EMA/derivada no se
                    // enfríen y disparen un pico de lead al volver a altitud/Karoo tras un tramo en ruta
                    // (revisión adversarial #3).
                    // The compensator's INPUT SOURCE switches here between the altitude-derived grade
                    // and the Karoo grade, and the two differ systematically (the Karoo's lags ~6 s —
                    // the whole reason the altitude path exists). That switch is a step exactly like a
                    // stream gap, and it happens far more often: every stop-and-restart now guarantees
                    // one, because the speed guard clears the deriver's window.
                    if (reseedForHold || st.gradeHold.noteAltGradeAvailable(altGrade != null))
                        st.gradeCompensator.reseed()
                    val compensated = st.gradeCompensator.update(altGrade ?: lastGoodSlope, nowMs)
                    // Smoother fed every tick so it is warm whenever route becomes the source.
                    val routeSmoothed = routeGrade?.let { st.routeGradeSmoother.update(it, nowMs) }
                    val (slopePercent, gradeSrc) = selectGrade(altGrade, compensated, routeSmoothed)
                    val tempC: Double? = bundle.weatherTempC ?: run {
                        if (config.useKarooTemp && bundle.karooTemp is StreamState.Streaming)
                            bundle.karooTemp.getValueOrDefault() - KAROO_TEMP_SENSOR_BIAS_C else null
                    }
                    val pressurePa: Double? = bundle.weatherPressureHpa?.times(100.0)
                    // El gate de pedaleo se resuelve AQUÍ (y no dentro de calculatePowerBike) para que
                    // pueda entrar en el log de diagnóstico: sin él, el arreglo del corte de cadencia no
                    // es verificable desde una marcha real.
                    val cadenceLive = bundle.values.cadence is StreamState.Streaming
                    val isPedaling = if (cadenceLive) {
                        st.cadenceGate.update(bundle.values.cadence.getValueOrDefault(), nowMs)
                    } else st.cadenceGate.updateAbsent(nowMs, moving)

                    // Diagnostic (throttled, only when the rider enabled file logging). Compara las
                    // fuentes de pendiente (Fase 1 y Fase 2) y — igual de importante — deja constancia
                    // del ENTORNO que entró en el cálculo: viento, temperatura y presión. Sin eso, tras
                    // la marcha hay que RECONSTRUIR el viento, y esa reconstrucción movió el residuo de
                    // una marcha real casi dos puntos, suficiente para justificar cambios de modelo que
                    // no hacían falta. Lo que no se registra, se acaba inventando.
                    if (FileLogTree.enabled && nowMs - lastGradeLogMs >= 3_000L) {
                        lastGradeLogMs = nowMs
                        Timber.tag("GRADE").d(
                            "route=%s alt=%s karoo=%.1f used=%.1f src=%s elev=%.0f v=%.1f " +
                                "wind=%s temp=%s press=%s cad=%s ped=%d",
                            routeGrade?.let { "%.1f".format(it) } ?: "—",
                            altGrade?.let { "%.1f".format(it) } ?: "—",
                            lastGoodSlope, slopePercent, gradeSrc, heldElevation, speedMs,
                            if (bundle.values.headwind is StreamState.Streaming)
                                "%.1f".format(bundle.values.headwind.getValueOrDefault()) else "—",
                            tempC?.let { "%.1f".format(it) } ?: "—",
                            pressurePa?.let { "%.0f".format(it / 100.0) } ?: "—",
                            // El VALOR, no solo "live": el 2026-09-12 hubo muestras con ped=0
                            // mientras el Karoo grababa 68 rpm, y con "live" no se puede saber si
                            // falla el gate o si el stream traia una cadencia baja de verdad.
                            if (cadenceLive) "%.0f".format(bundle.values.cadence.getValueOrDefault())
                            else "absent",
                            if (isPedaling) 1 else 0,
                        )
                    }

                    val est = calculatePowerBike(
                        userMass, config, bundle.values, slopePercent, heldElevation, acceleration, tempC, pressurePa, userFtp, isPedaling
                    )
                    // calculateCyclingWattage returns the cap applied to the SIGNED total (so a big
                    // acceleration spike can't show an absurd instant value); we floor it here — to 0, or
                    // to the pedalling floor below.
                    // Floor PER SAMPLE — a real power meter never reports negative, so for the comparison
                    // (and NP, which 4th-powers values) to be apples-to-apples the estimate must floor too.
                    // GPS-acceleration noise is handled by AccelerationTracker's EMA, not by allowing
                    // negative power (NP can't average signed samples — (−x)⁴ = (+x)⁴).
                    // No output gate here: calculateCyclingWattage already returns 0 when (no force-power AND
                    // not pedalling), where "pedalling" is the cadence sensor or — with no cadence — `moving`.
                    // A previous `if (!moving) 0.0` here ALSO zeroed power on slow climbs / GPS dropouts and
                    // overrode the force-power toggle; gating only inside the estimator fixes all three.
                    val rawSigned = est.calculateCyclingWattage()
                    // Manual per-bike correction of the estimate (identity when both are 0). Applied to the
                    // floored value so the recorded/broadcast/NP watts all reflect it (single choke point).
                    // Pedalling floor (see CyclingWattageEstimator): only moving, with live speed and fresh cadence.
                    val floorW = est.pedallingFloorW(cadenceMeasured = pedallingFloorEligible(
                        moving, bundle.values.speed is StreamState.Streaming, cadenceLive,
                        System.currentTimeMillis() - st.lastCadenceMs,
                    ))
                    val instantW = applyPowerOffset(
                        maxOf(floorW, rawSigned),
                        config.estPowerFactorPct.toDoubleLocale(),
                        config.estPowerOffsetW.toDoubleLocale(),
                    )
                    // Field calibration: while recording with a real meter present, accumulate the
                    // CdA + per-surface-Crr least-squares regression of REAL power vs the model regressors.
                    // Only learn Crr/CdA from a FRESH grade. During a hold (or right after one) the
                    // model's slope is wrong while the real meter's power is right, so the residual is
                    // biased — and this fit is then OFFERED to the rider to apply to their bike.
                    // Gate on the source that actually produced slopePercent. Checking the Karoo grade
                    // stream instead would starve the calibrator to ZERO samples on a device whose
                    // ELEVATION_GRADE is flaky but whose ELEVATION stream is healthy — the model's slope
                    // is fine there, it just came from the altitude path.
                    val gradeFresh = routeGrade != null || altGrade != null ||
                        bundle.values.slope is StreamState.Streaming
                    if (recording && gradeFresh) realPowerProvider?.invoke()?.let { rp ->
                        est.calibrationRegressors(rp)?.let { (y, x1, x2) ->
                            fieldCalibrator.add(y, x1, x2, resolveSurfaceForCalc(config))
                        }
                    }
                    // Un tick que empezó ANTES del cancel() llega hasta aquí (no hay puntos de
                    // suspensión en el bloque). Sin esto publicaría potencia y hasSample DESPUÉS de
                    // soltar el último consumidor. ensureActive() aborta la generación cancelada.
                    ensureActive()
                    latestInstantW = instantW                  // floored → metrics (incl. NP) match a real meter
                    _instantW.value = instantW                 // instant field: non-negative display
                    // Only a REAL speed sample counts as "we have data". The first combine tick now
                    // carries NotAvailable on every stream, so flipping this unconditionally made the
                    // field stop showing "searching" and display a confident 0 W within ~1 s of start.
                    if (!_hasSample.value && bundle.values.speed is StreamState.Streaming)
                        _hasSample.value = true
                }
        }

        metricJob = engineScope.launch {
            // La ventana de 3 s es un valor LIVE, como instant: no debe cruzar un stop/re-acquire
            // (si no, mezcla muestras separadas por una desconexión: [300,300] + 0 -> ~200 W).
            // Local por la misma razón que PipelineState. npCalc/runningAvg NO: son agregados de
            // SESIÓN y sobreviven a propósito dentro de la misma marcha (RideResetGate los limpia).
            val ma3s = MovingAverage(windowSamples = 3)
            while (isActive) {
                // Self-clock for the 1Hz metric tick. Acceptable here; the FIT-file
                // cadence is driven separately by ELAPSED_TIME elsewhere.
                delay(1.seconds)
                // Consume deferred accumulator reset on the metric-loop thread so the
                // .reset()/.add(...) mutations never race across threads.
                if (pendingReset) {
                    ma3s.reset(); npCalc.reset(); runningAvg.reset()
                    pendingReset = false
                }
                val w = latestInstantW   // already floored to ≥0 (matches a real meter for NP/avg/3s)
                if (w.isNaN()) continue
                // The 3s moving average accumulates every tick by design (NOT gated by `recording`,
                // unlike NP/avg below).
                _power3sW.value = ma3s.add(w)
                if (recording) {
                    // NP incluye los ceros: es la definicion de Coggan (la ventana de 30 s ya
                    // absorbe el freewheel) y es lo que hace el Karoo — su normalized_power y
                    // nuestro est_np coincidieron en 160 vs 158 W el 2026-09-12.
                    npCalc.add(w)
                    // La MEDIA los excluye, porque el Karoo excluye los ceros en avg_power. Sin
                    // esto las dos cifras del resumen no son comparables: esa misma marcha dio
                    // avg_power=143 W (Karoo, sin ceros) frente a est_avg=110 W (nuestro, con
                    // ceros), y el estimador parecia un 23 % bajo cuando iba un 5 % bajo.
                    if (w > 0.0) runningAvg.add(w)
                    _npW.value = npCalc.value
                    _avgW.value = runningAvg.value
                }
            }
        }
    }

    private fun stopPipeline() {
        Timber.d("PowerEstimationEngine: stop")
        engineJob?.cancel(); engineJob = null; pipelineJob = null; metricJob = null
        _hasSample.value = false
        latestInstantW = Double.NaN
        _instantW.value = Double.NaN
        // _power3sW is a LIVE rolling value like instant (fed every metric tick regardless of
        // `recording`), so it must not survive a pipeline stop either — otherwise a re-acquire can
        // publish a stale pre-pause 3s value while est_power is still NaN. _npW/_avgW are SESSION
        // aggregates (gated on `recording`, reset via RideResetGate on Idle->Recording) and are left
        // alone here.
        _power3sW.value = Double.NaN
        // Los filtros con memoria y el contador de "moving" YA NO se resetean aquí: viven en
        // PipelineState, dentro de la corrutina, así que la generación cancelada se los lleva y la
        // siguiente arranca limpia. Resetearlos desde este hilo era la carrera que documenta
        // PipelineState. Lo mismo la ventana de 3 s, ahora local al metricJob.
        // Drop route state (a stale profile/position must not drive grade after a re-acquire).
        routeProfile = null; routeDistanceM = 0.0; routeRejoinM = null; distToDestM = Double.NaN; onRoute = false
        // La superficie viva la escribe OTRA corrutina y se considera fresca 120 s: sin esto, un
        // stop + desplazamiento + re-acquire sin GPS inmediato reutilizaría la superficie anterior.
        liveSurfaceSample = null
        // Aparte quedan SOLO los agregados de sesión (_npW/_avgW), que gestiona RideResetGate.
    }

    private fun calculatePowerBike(
        userMass: Double,
        config: ConfigData,
        values: RealKarooValues,
        slopePercent: Double,
        elevation: Double,
        acceleration: Double,
        temperatureC: Double?,
        pressurePa: Double?,
        userFtp: Int,
        // Resuelto por el colector (ver el log GRADE): aquí ya sólo se consume.
        isPedaling: Boolean,
    ): CyclingWattageEstimator {
        val speed = values.speed.getValueOrDefault()
        val finalHeadwind = values.headwind.getValueOrDefault()

        val isforcepower = config.isforcepower
        // "Is pedalling": from the cadence sensor when present, else from sustained MOVEMENT. This is the
        // fix for the rider's "only calculate when pedalling" toggle being ignored with no cadence sensor:
        // we no longer force power on — without cadence, not-moving counts as not-pedalling, so the toggle
        // (isforcepower=false) correctly yields 0 on a stationary unit. With the toggle OFF (isforcepower
        // =true) power is computed regardless, exactly as before.
        val ftp = if (config.useProfileFtp && userFtp > 0) userFtp.toDouble()
        else config.ftp.toDoubleLocale()

        return CyclingWattageEstimator(
            slope = slopePercent / 100,
            totalMass = userMass + config.bikeMassKg(),
            rollingResistanceCoefficient = config.rollingResistanceCoefficient.toDoubleLocale(),
            dragCoefficient = config.dragCoefficient.toDoubleLocale(),
            speed = speed,
            elevation = elevation,
            windSpeed = finalHeadwind,
            powerLoss = config.powerLoss.toDoubleLocale() / 100,
            frontalArea = config.frontalArea.toDoubleLocale(),
            ftp = ftp,
            isPedaling = isPedaling,
            surface = resolveSurfaceForCalc(config).factor,
            isforcepower = isforcepower,
            temperatureC = temperatureC,
            pressurePa = pressurePa,
            acceleration = acceleration,
        )
    }

    private fun freshLiveSurface(): KarooSurface? =
        liveSurfaceSample?.takeIf { System.currentTimeMillis() - it.second < SURFACE_MAX_AGE_MS }?.first

    @Volatile private var lastSurfaceLogKey: String? = null

    /**
     * Effective surface used by the calc, plus a diagnostic log (when logging is on) that makes the
     * source explicit so deviations can be correlated: whether it's the LIVE map classification or a
     * fallback to the rider's PRESET (feature off / no map data). Logged only on change → no spam.
     */
    private fun resolveSurfaceForCalc(config: ConfigData): KarooSurface {
        val live = freshLiveSurface()
        val effective = effectiveSurface(config, live)
        if (FileLogTree.enabled) {
            val source = when {
                !config.useRouteSurface -> "preset(feature-off)"
                live == null -> "preset(no-live-data)"
                else -> "live-map"
            }
            val key = "${effective.name}/$source"
            if (key != lastSurfaceLogKey) {
                lastSurfaceLogKey = key
                Timber.tag("SURFACE").d(
                    "effective=%s (factor=%.2f) source=%s preset=%s",
                    effective.name, effective.factor, source, config.surface.name
                )
            }
        }
        return effective
    }
}
