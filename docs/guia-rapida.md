# KPower — Guía rápida (español)

*[English version](quick-start.md)*

KPower es un medidor de potencia para **Karoo 2 / 3** que funciona **sin potenciómetro**: *estima* la
potencia con un modelo físico (pendiente + resistencia a la rodadura + aerodinámica con densidad real
del aire + aceleración, menos pérdidas de transmisión). Y si **tienes** un potenciómetro real, KPower
puede leerlo para enriquecer el FIT grabado — con un **matiz de emparejamiento** importante (ver abajo).

> **Novedades en 3.2:**
> - **La pendiente sale primero de la altitud; el perfil de la ruta solo de respaldo.** Medido contra un
>   potenciómetro real en dos salidas MTB, la pendiente de la ruta era la menos precisa (más suave que el
>   terreno y con la posición a veces retrasada). Con la altitud primero el error segundo a segundo baja
>   ~40 % en esos tramos y las subidas fuertes dejan de quedarse cortas (−11 % → −2 %).
> - **Adiós a los casi 0 W pedaleando en llano y bajada:** con sensor de cadencia, el estimado ya no baja
>   de ~13 % de tu FTP mientras pedaleas y ruedas (≈30 W con FTP 232). Probado en seis salidas con
>   medidor real: menos error en las seis, llano y bajada más cerca del medidor, subidas igual. Sin sensor
>   de cadencia no cambia nada.

> **Novedades en 3.1:**
> - **Adiós a los 0 W en repechos con ruta cargada:** en rampas cortas la posición sobre el perfil de la
>   ruta puede desviarse unas decenas de metros y la pendiente salía con el signo cambiado. Ahora, si la
>   pendiente de altitud y la del Karoo coinciden y la de la ruta no, KPower ignora la ruta esos segundos.
> - **El estimado ya no se queda en blanco por no tener bici:** borrar la última bici dejaba el estimador
>   sin configuración toda la salida. Ya no se puede borrar la última, y una lista vacía muestra (y usa)
>   la bici por defecto.

> **Novedades en 3.0 (gran salto respecto a 1.9.x):**
> - **Estimador rehecho:** pendiente casi sin retraso (de la altitud y del perfil de la ruta cargada), término
>   de aceleración, densidad del aire con temperatura/presión reales, rodadura según tu neumático y la
>   **superficie real** leída de los mapas offline, área frontal según altura y peso, modo simple, una
>   bici por perfil del Karoo y ajuste de potencia (offset).
> - **Dinámicas de ciclismo avanzadas (nuevo):** con un medidor ANT+ real, KPower graba en el FIT lo que el
>   Karoo no puede: **par** (total y por pierna), **power phase** y pico, **PCO**, posición y baricentro,
>   además de balance, eficacia del par y suavidad.
> - Las dinámicas son nuevas: si algo no cuadra, **[envíame el registro](#algo-falla)**.

> **Regla ANT+:** un medidor **no** puede leerse por ANT+ desde el Karoo y desde KPower a la vez (comparten
> la radio ANT+; el primero que lo engancha se lo queda, el otro se queda sin señal). Para que KPower lo lea
> **junto** al Karoo, empareja el medidor al Karoo por **BLE** (deja el ANT+ libre para KPower). Si tu medidor
> es **solo ANT+**, elige uno: o lo lee el Karoo, o lo lee KPower (sensor virtual **KPW** como fuente).

> La potencia es una **estimación**, no una medición. Los parámetros importan — ver
> **[configuration.md](configuration.md)** (en inglés).

## ¿Cuál es mi caso?

| Tu caso | Empareja como potencia del Karoo | Campos KPower que añadirías |
|---|---|---|
| **Sin potenciómetro** | **KPW Estimated** | ninguno (el Karoo ya da potencia/NP); opcional Est. Power / 3s / NP |
| **Medidor real + quiero el estimado (comparar)** | el medidor real (nativo, BLE o ANT+) | Est. Power / 3s / NP |
| **Dos medidores a la vez** | medidor A (nativo) | Real Power / 3s / NP (muestran el 2º medidor) |
| **Medidor real + extras al FIT** (par, power phase, PCO) | el medidor real por **BLE** al Karoo, y **activo en KPower** (ANT+) | ninguno en pantalla; KPower enriquece el FIT. Solo ANT+ → usa la fila de offset |
| **Offset aplicado a lo grabado** | **KPW &lt;tu medidor&gt;** (medidor solo en KPower) | ninguno; el Karoo graba la potencia corregida |

## Pasos

**1) Sin potenciómetro (solo estimación)**
1. Pestaña *Estimador* → **+** → rellena la bici (modo simple: preset, altura, neumático, peso). El FTP sale de tu perfil del Karoo.
2. En el Karoo: **perfil de ruta → sensores → empareja “KPW Estimated”** como fuente de potencia.
3. Rueda. Potencia, NP, TSS y zonas funcionan de forma nativa.

**2) Medidor real + estimado (comparar)**
1. *Medidor real* → **Escanear → Añadir → Activar**.
2. Empareja el medidor **nativo** en tu perfil de ruta (el Karoo muestra potencia, cadencia, balance, eficacia del par, suavidad y par).
3. Añade **Est. Power / 3s / NP** para ver el estimado junto a la potencia nativa.
4. Activa **“Grabar estimada (FIT)”** para comparar luego en [intervals.icu](https://intervals.icu).
5. ¿Ves un sesgo constante frente al medidor real? Ajústalo en **Ajuste de potencia** (Factor % y/o
   Offset W): `Corregida = P × (1 + Factor/100) + Offset`. A 0 no toca nada. Está en modo simple y avanzado.

**3) Dos medidores a la vez (A vs B)**
El Karoo graba **una** fuente de potencia: empareja **A nativo** y **activa B en KPower**. Los campos
**Real Power / 3s / NP** muestran **B** → así ves A (nativo) y B (KPower) a la vez. Caso raro.
(Son medidores **distintos**, así que no hay conflicto ANT+.)

**4) Medidor real + extras al FIT (par, power phase, PCO…)**
1. *Medidor real* → **Escanear → Añadir → Activar**.
2. Empareja el medidor al Karoo **por BLE** (así KPower lo lee por ANT+ **sin conflicto** — ver la regla
   ANT+ de arriba). Medidor **solo ANT+**: no puedes tener ambos; usa el sensor virtual **KPW** como fuente
   del Karoo (KPower lee el medidor por ANT+, aplica tu offset y graba todas las dinámicas como dev fields).
3. El Karoo muestra las dinámicas nativas en vivo; KPower añade al FIT lo que el Karoo no graba (par,
   power phase, PCO, barycenter).

**5) Offset aplicado a la potencia grabada**
El **split** (setup 4) graba el medidor **crudo** en el Karoo, así que el offset **no** llega a la grabación.
Para que sí: empareja el medidor **solo en KPower** y pon **“KPW &lt;tu medidor&gt;”** (p. ej. *KPW Rally 200*) como fuente del Karoo.
KPower aplica el offset y reemite → el Karoo graba la potencia **corregida** (sin dinámicas nativas; KPower
las graba todas como dev fields).

## Importante

**El Karoo ya muestra balance / eficacia del par / suavidad / par de forma nativa** con un medidor
emparejado nativo, así que KPower **no** los duplica en pantalla — **salvo dos campos Balance I/D** (instantáneo
y media de sesión ponderada por potencia), para el caso **KPW-virtual (offset)** donde el Karoo no muestra dinámicas
nativas. Con medidor real, lo que aporta KPower está en el **FIT**: par, power phase, PCO, barycenter (el Karoo no los graba). Detalle:
**[real-meter-and-fit.md](real-meter-and-fit.md)** (en inglés).

**¿Y dónde se ve luego?** Lo mejor: **intervals.icu**, ahí aparecen todos los campos solos. En **Garmin
Connect** verás la eficacia de par / fluidez de pedaleo / balance nativos (si emparejaste el medidor
nativo), pero lo propio de KPower (par, fase de potencia, desplazamiento del centro de la plataforma,
barycenter) sale como gráficos "developer" aparte, no dentro de su sección "Cycling Dynamics" — sin el
arco de fase de potencia (limitación del SDK, no un bug). **Strava** ignora los developer fields.

## ¿Algo falla?

Pestaña *Medidor real* → activa **Registro de diagnóstico**, reproduce el problema y pulsa **Enviar
registro de la última salida** (si el Karoo no estuvo conectado a la app Companion durante la salida).
Después abre un [issue en GitHub](https://github.com/lockevod/Karoo-KPower/issues) con lo que viste, la
fecha/hora de la salida y tu modelo de medidor. Antes de enviarlo se quitan el GPS y los identificadores
de sensores. Detalles (en inglés):
**[real-meter-and-fit.md](real-meter-and-fit.md#reporting-a-problem-dynamics-pairing-estimate)**.

## Instalación

**Tienda de extensiones del Karoo (recomendado):** en el Karoo abre la **tienda de extensiones**
(Extensions store) → **KPower** → **Instalar**. Las actualizaciones llegan solas.

**Sideload (versiones previas):** Karoo 3 (v ≥ 1.527): abre en el móvil el [APK más reciente](https://github.com/lockevod/Karoo-KPower/releases/latest/download/kpower.apk)
→ compartir a la app **Hammerhead Companion** → instalar. Karoo 2: activa el sideload y
`adb install app-release.apk`.

> **¿Vienes de la 1.9.5 / 1.9.6?** Actualiza sin más (tienda o sideload, sin desinstalar): tus bicis se
> conservan y se abren en modo Avanzado con los mismos valores. Desde **< 1.9.5**: desinstala primero
> (formato de datos incompatible).
