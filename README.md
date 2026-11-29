# RUFFS para Android

App de Android para usar **RUFFS** desde el teléfono. Es una capa nativa (Kotlin)
sobre la interfaz web de tu servidor RUFFS que añade lo que el WebView de Android
no trae: micrófono y dictado, palabra de activación, voz (TTS), notificaciones,
portapapeles, compartir y descargas a `Descargas/RUFFS`.

## Descargar

**[Descarga el APK desde Releases](../../releases/latest)** (`RUFFS.apk`).

1. Abre el archivo en el teléfono (Android 8 o superior).
2. Si Android lo pide, permite instalar apps de esa fuente.
3. Abre RUFFS y sigue el primer inicio.

**¿Tienes un reloj con Wear OS?** Descarga también **`RUFFS-Reloj.apk`** para hablarle a RUFFS
desde la muñeca: ver [Reloj (Wear OS)](#reloj-wear-os).

Necesitas tu propio servidor RUFFS funcionando en un PC y, para usarlo fuera de
casa, [Tailscale](https://tailscale.com/download) en el PC y en el teléfono.

## Primer inicio

Cada persona conecta la app con **su** RUFFS:

1. En el PC con RUFFS, RUFFS tiene que escuchar fuera del equipo
   (`APP_BIND=0.0.0.0` en `.env`; los instaladores ya lo hacen).
2. En el teléfono, abre Tailscale y conéctate a tu red.
3. Abre la app y escribe la IP de Tailscale del PC (`100.x.y.z`) o su nombre
   MagicDNS (`tu-pc.tailXXXX.ts.net`). Si no pones puerto se usa `7100`.
   También puedes escanear o pegar el código de emparejamiento de RUFFS
   (`/api/companion/pair`, como administrador).
4. Inicia sesión en la pantalla de acceso de RUFFS.

Se pueden añadir varias direcciones (Tailscale y la Wi‑Fi de casa): la app usa
la primera que responda y cambia de ruta sola si cambias de red.

## Tirar para recargar

Desliza hacia abajo desde cualquier parte cuando lo que ves está arriba del todo.
Vibra al pasar el punto de recarga y el círculo usa los colores de tu tema.

- No se activa al arrastrar burbujas/chips, ventanas, listas ordenables o
  deslizadores de RUFFS, ni tras una pulsación larga, ni en campos de texto,
  modales o listas que no estén arriba.
- No recarga mientras RUFFS está respondiendo (lo cortaría).
- Guarda lo que estabas escribiendo y lo devuelve tras recargar.
- Comprueba el servidor antes de recargar: si no responde, prueba tus otras
  direcciones y, si ninguna responde, deja la página como estaba.
- En la pantalla de "No encuentro tu RUFFS", tirar hacia abajo reintenta.

## Opciones de la app (1.2)

Mantén pulsado el icono → **Opciones**. Todo es opcional:

- **Compartir → RUFFS** desde cualquier app (texto, enlaces, fotos, PDF… hasta 10
  archivos de 200 MB): abre un chat nuevo con todo adjunto, listo para escribir qué quieres.
- **Avisos con la app cerrada** (activado): recordatorios a su hora exacta (alarmas
  locales) y avisos de tareas terminadas (se consultan cada ~15 min en
  `/api/companion/notifications`, que no le quita los avisos a la página del PC).
- **Escuchar «Ruffs» con la app cerrada** (desactivado): reconocimiento en el teléfono,
  sin internet (Vosk, modelo de ~40 MB que se descarga al activarlo). Solo con la
  pantalla encendida salvo que se active también «con la pantalla apagada»; se pausa en
  modo ahorro de batería y con menos del 15 %. Con «Mostrar sobre otras apps» se abre sola.
- **Asistente del teléfono**: RUFFS puede ser la app de asistencia (mantener pulsado inicio/encendido).
- **Bloqueo con huella, rostro o PIN** (desactivado): al abrir y tras 0/1/5/15 min fuera.
  Al abrirse por voz con el teléfono bloqueado, primero hay que desbloquearlo.
- **Actualizaciones**: avisa de versiones nuevas publicadas en GitHub, las descarga y
  comprueba que estén firmadas con la misma clave antes de instalarlas.

Batería: en segundo plano la página de RUFFS se pausa a los 30 s (salvo si está
respondiendo, grabando o hablando); los avisos los trae la sincronización nativa.

## Reloj (Wear OS)

`RUFFS-Reloj.apk` (módulo `wear/`): pregúntale a RUFFS por voz desde la muñeca. Funciona
en relojes con **Wear OS 3, 4 o 5** emparejados con un teléfono Android que tenga la app de
RUFFS **1.4 o superior** (el reloj no habla directo con tu PC: el teléfono le pasa la
pregunta a tu RUFFS con tu sesión y le devuelve la respuesta).

- **Hablar**: abre el micrófono; mantén pulsado para escribir. La respuesta se ve como
  texto (se desplaza con la corona) y se lee en voz alta. Toca la respuesta para oírla
  otra vez (o para callarla).
- Mientras RUFFS piensa, la pantalla se queda encendida (si se apagara, Wear OS volvería
  a la esfera). Si una respuesta se pierde por el camino, el reloj se la vuelve a pedir
  al teléfono.
- **⚙ Ajustes** (al final de la pantalla):
  - **Sincronizar**: prueba toda la cadena y dice qué falla: teléfono conectado, app de
    RUFFS del teléfono, tu PC, la sesión y la voz del reloj.
  - **Voz**: automática (la del reloj; si el reloj no tiene voz instalada, el teléfono lee
    la respuesta y le manda el audio), del reloj o del teléfono. También la velocidad y
    «Probar voz».
  - Pantalla encendida al pensar, leer respuestas sí/no y borrar historial.
- **Tile** (pantalla rápida junto a la esfera): última respuesta y botón «Hablar».
- **Acceso en la esfera** (complicación «Hablar con RUFFS»), si tu esfera lo permite.
- Las preguntas van al chat «Reloj» de RUFFS, en modo agente (recordatorios, calendario,
  búsquedas…). Las respuestas que llegan con la app cerrada salen como notificación.

### Instalar en el reloj (sin Play Store)

Se instala una sola vez desde el PC, por Wi-Fi:

1. **Teléfono**: instala RUFFS 1.4 o superior (o actualiza desde la app).
2. **Reloj → modo desarrollador**: Ajustes → Sistema → Acerca de → Versiones → toca
   «Número de compilación» 7 veces.
3. **Reloj → depuración por Wi-Fi**: Ajustes → Opciones para desarrolladores → activa
   «Depuración ADB» y «Depuración inalámbrica». El reloj y el PC deben estar en la misma
   red Wi-Fi (no basta con Bluetooth).
4. En «Depuración inalámbrica» toca **«Vincular nuevo dispositivo»**: muestra una IP:puerto
   y un código de 6 dígitos. En el PC:
   ```
   adb pair IP:PUERTO_DE_VINCULACION CODIGO
   adb connect IP:PUERTO
   adb install RUFFS-Reloj.apk
   ```
   (el segundo puerto es el que aparece en la pantalla principal de «Depuración inalámbrica»).
5. Desactiva la depuración al terminar (ahorra batería).
6. **Tile**: desde la esfera desliza a la izquierda hasta el final → «+» → RUFFS.
   **Esfera**: mantén pulsada la esfera → Personalizar → toca una complicación → RUFFS.

`adb` viene con el SDK de Android (`platform-tools`).

### Sin PC: desde el teléfono

1. Descarga `RUFFS-Reloj.apk` en el teléfono (desde [Releases](../../releases/latest)).
2. Conecta el reloj al **mismo Wi-Fi** que el teléfono (o al punto de acceso del teléfono).
3. En el reloj activa el modo desarrollador, «Depuración ADB» y «Depuración inalámbrica»
   (pasos 2 y 3 de arriba).
4. En el teléfono usa una app que instale APKs en relojes por depuración inalámbrica
   (por ejemplo «Wear Installer 2» en Play Store): vincúlala con el código de
   «Vincular nuevo dispositivo» del reloj y elige `RUFFS-Reloj.apk`.

Para actualizar el reloj se repite lo mismo con el APK nuevo (se instala encima y conserva
los ajustes). Después abre RUFFS en el reloj → ⚙ Ajustes → **Sincronizar**.

### Si algo falla

Abre ⚙ Ajustes → **Sincronizar** en el reloj; cada línea con ✗ dice qué revisar:

- *Teléfono no conectado*: Bluetooth del reloj, y que el teléfono esté cerca.
- *Conectado, pero sin la app de RUFFS 1.4*: actualiza la app del teléfono y ábrela una vez.
- *Tu PC no responde*: RUFFS apagado en el PC, o el teléfono fuera de tu red / Tailscale.
- *Falta iniciar sesión*: abre la app del teléfono e inicia sesión.
- *El reloj no tiene voz instalada*: con «Voz: automática» se usa la del teléfono.

## Compilar

Requisitos: Android Studio (o el SDK de Android con `ANDROID_HOME`) y JDK 17+.

```bash
./gradlew assembleDebug
```

El APK queda en `app/build/outputs/apk/debug/app-debug.apk`.

### Versión firmada

Una sola vez, crea tu clave de firma (te pide la contraseña; la clave queda en
`%USERPROFILE%\.ruffs-firma\` y la configuración en `keystore.properties`, que
git ignora):

```bash
powershell -ExecutionPolicy Bypass -File scripts/crear-clave-firma.ps1
```

Luego `./gradlew assembleRelease` genera `app/build/outputs/apk/release/app-release.apk`
firmado con esa clave. El APK oficial de Releases está firmado con la clave de
RUFFS; una versión que compiles tú tendrá otra firma y no se instalará encima.

## Estructura

| Archivo | Qué hace |
|---|---|
| `app/src/main/kotlin/com/ruffs/companion/MainActivity.kt` | WebView, conexión al servidor, ventanas emergentes, permisos, descargas, botón Atrás |
| `app/src/main/assets/ruffs_bridge.js` | Puente inyectado en la página: micrófono, voz, notificaciones, portapapeles, descargas |
| `.../NativeBridge.kt` | Lado Android del puente (`window.RuffsNative` / `window.Android`) |
| `.../ServerConfig.kt`, `ServerProbe.kt` | Direcciones del servidor y detección de la que responde |
| `.../SettingsActivity.kt` | Pantalla de primer inicio / servidor (QR, pegar código, probar) |
| `.../PullToRefreshLayout.kt` | Tirar para recargar: decide si el gesto es una recarga sin romper los arrastres de RUFFS |
| `.../SpeechManager.kt`, `TtsManager.kt`, `NativeRecorder.kt` | Reconocimiento de voz, síntesis de voz y grabación |
| `.../FileSaver.kt`, `WebNotifier.kt` | Descargas y notificaciones |

## Origen

La versión para Android (APK) de Odysseus la creé yo,
[kgalvezgonzalezz](https://github.com/kgalvezgonzalezz), como proyecto personal:
hasta la fecha, que yo sepa, nadie más en el mundo había creado su propia versión
de Odysseus para Android. RUFFS para Android parte de esa app y está reescrita
para RUFFS.

## Estrellas

Si te sirve, deja una ⭐: el contador se actualiza solo.

<p align="center">
  <a href="https://github.com/kgalvezgonzalezz/ruffs-android/stargazers">
    <img alt="Estrellas en GitHub" src="https://img.shields.io/github/stars/kgalvezgonzalezz/ruffs-android?style=for-the-badge&logo=github&label=Estrellas&color=8b5cff&cacheSeconds=300">
  </a>
</p>

<p align="center">
  <a href="https://star-history.com/#kgalvezgonzalezz/ruffs-android&Date">
    <img alt="Historial de estrellas" width="600" src="https://api.star-history.com/svg?repos=kgalvezgonzalezz/ruffs-android&type=Date">
  </a>
</p>
