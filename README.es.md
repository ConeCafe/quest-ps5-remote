# Quest PS5 Remote XR (Español)

> 🇬🇧 **[Read this guide in English (README.md)](README.md)**

Cliente nativo de **PlayStation 5 Remote Play** desarrollado desde cero para **Meta Quest 3** (compatible con Quest 2 / Quest Pro / Quest 3S), con **Cine 3D curvo en OpenXR**, **Passthrough de Realidad Mixta** regulable, decodificación por hardware **1080p60 H.265 (HEVC)** con supermuestreo y enfoque del compositor de Meta, controles nativos **Quest Touch Plus** y soporte simultáneo para mando **DualSense por Bluetooth**.

---

## Características

- **Cine 3D Curvo Nativo (OpenXR)**: vídeo `MediaCodec` sin copias intermedias directamente sobre una capa curva `XrCompositionLayerCylinderKHR` (con opción plana, tamaño ajustable ~70"–250" y curvatura 0–100%).
- **Supermuestreo y Enfoque del Compositor de Meta**: usa `XR_FB_composition_layer_settings` (`QUALITY_SUPER_SAMPLING` + `QUALITY_SHARPENING`) para máxima nitidez en vídeo 1080p y texto del menú.
- **Passthrough de Realidad Mixta Regulable**: opacidad en tiempo real (`XR_FB_passthrough`) desde 0% (sala de cine totalmente oscura) hasta 100% (visión completa de tu habitación).
- **Protocolo PS5 Remote Play Completo Desde Cero**: descubrimiento LAN UDP 9302 y Wakeup desde reposo, vinculación y control TCP 9295, intercambio secp256k1 ECDH, transporte UDP cifrado Takion v12, corrección de paquetes perdidos Cauchy Reed-Solomon (FEC) y audio estéreo Opus 48 kHz de baja latencia.
- **Control Dual Simultáneo**: juega directamente con los mandos **Meta Quest 3 Touch Plus** (con puntero láser en el HUD 3D y vibración estéreo segura) y/o con un mando **PS5 DualSense** emparejado por Bluetooth.
- **Interfaz Bilingüe (Español e Inglés)**: detecta el idioma de tus Quest automáticamente e incluye un botón **`ES / EN`** para cambiar al instante tanto en el menú 3D como en los ajustes 2D.
- **Privacidad Primero**: no incluye ningún Account ID de PSN por defecto, cero telemetría y cero servidores externos — las claves de vinculación se guardan únicamente en el almacenamiento local de tus gafas.

---

## 1. Requisitos Previos

### En tu PlayStation 5
1. Conecta la PS5 a la **misma red local (LAN)** que tus Meta Quest 3 (muy recomendable **cable Ethernet** en la PS5 + **Wi-Fi 5 GHz / Wi-Fi 6** en las Quest 3).
2. Activa el Uso a distancia:
   - Ve a **Ajustes > Sistema > Uso a distancia** y activa **Activar Uso a distancia**.
3. *(Opcional, para despertar la PS5 desde Modo reposo)*:
   - Ve a **Ajustes > Sistema > Ahorro de energía > Funciones disponibles en modo de reposo**.
   - Activa **Mantener conexión a Internet** y **Activar el encendido de la PS5 desde la red**.

### En tus Meta Quest 3
1. Activa el **Modo desarrollador** desde la app móvil de Meta Horizon (Ajustes > Dispositivos > Ajustes del visor > Modo desarrollador).
2. Conecta las Quest 3 al PC por USB-C y acepta el aviso **"Permitir depuración USB"** dentro de las gafas.

---

## 2. Cómo Conseguir los Parámetros Necesarios

Solo necesitas **3 datos una única vez** para vincular tu PS5 en red local:

| Parámetro | Cómo obtenerlo |
| :--- | :--- |
| **1. IP local de la PS5** | Se detecta sola pulsando **Buscar PS5 en red** (UDP 9302), o consúltala en tu PS5 en **Ajustes > Red > Estado de la conexión > Ver estado de la conexión > Dirección IP** (ej. `192.168.1.100`). |
| **2. PSN Account ID** | Tu identificador numérico de 64 bits de PlayStation Network (**NO** es tu correo ni tu contraseña). Mira las instrucciones seguras abajo. |
| **3. PIN de 8 dígitos** | En tu PS5 ve a **Ajustes > Sistema > Uso a distancia > Vincular dispositivo**. ¡Mantén esa pantalla abierta hasta que termine la vinculación! |

### Cómo Obtener tu PSN Account ID de Forma Segura

El protocolo local de vinculación de Sony (`POST /sie/ps5/rp/sess/rgst`) pide tu **PSN Account ID de 8 bytes** para que la PS5 sepa qué perfil autorizar. **Nunca introduzcas tu contraseña de PSN en páginas de terceros.**

Esta aplicación acepta directamente **los tres formatos habituales** (sin conversiones manuales):
- **Decimal de 64 bits sin signo** (ej. `1234567890123456789`)
- **Hexadecimal de 16 caracteres** (ej. `0102030405060708` o `0x0102030405060708`)
- **Base64** (8 bytes codificados, ej. `AQIDBAUGBwg=`)

#### Opción A — Por Nombre de Usuario Público (Sin Contraseña)
1. Abre una herramienta pública de consulta por usuario como [https://psn.flipscreen.games/](https://psn.flipscreen.games/).
2. Escribe **únicamente tu ID online público de PSN (tu nick)** — jamás tu correo ni contraseña.
3. Copia el valor **Encoded ID (Base64)** o el **Account ID (decimal)** que aparezca.

#### Opción B — Directamente Desde la Web Oficial de PlayStation (Sin Terceros)
1. Inicia sesión en [https://www.playstation.com](https://www.playstation.com) desde tu navegador de PC.
2. Abre las **Herramientas de desarrollador** (`F12`) > pestaña **Red (Network)** y recarga tu página de perfil.
3. Revisa cualquier respuesta JSON de `api.playstation.com` / `my.playstation.com` que contenga `"accountId"` y copia ese número (normalmente de 18–19 dígitos).

> **Aviso de seguridad:** Este repositorio **no contiene ningún Account ID por defecto**. Al vincular tu consola, la PS5 devuelve claves locales (`PS5-RegistKey` y `RP-Key`) que se almacenan **solo en las `SharedPreferences` privadas de tus Quest 3**. Nunca subas ni muestres tu Account ID ni tus claves en capturas, issues o forks públicos.

---

## 3. Cómo Compilar e Instalar en Meta Quest 3

### Opción A — Instalar un APK Ya Compilado (Más Rápido)
Si descargas un `.apk` desde [GitHub Releases](https://github.com/ConeCafe/quest-ps5-remote/releases):

1. Instala [Android Platform Tools (`adb`)](https://developer.android.com/tools/releases/platform-tools).
2. Conecta tus Quest 3 por USB y ejecuta:
   ```bash
   adb devices
   adb install -r QuestPS5RemoteXR.apk
   ```

### Opción B — Compilar Desde el Código Fuente

#### Requisitos de compilación
- **JDK 17** (ej. Eclipse Temurin 17)
- **Android SDK** (`compileSdk 34`, `build-tools 34.0.0`, `platform-tools`)
- **Android NDK** `26.3.11579264`
- **CMake** `3.22.1`

#### Pasos

1. Clona el repositorio:
   ```bash
   git clone https://github.com/ConeCafe/quest-ps5-remote.git
   cd quest-ps5-remote
   ```
2. Define la variable `ANDROID_HOME` (o crea un archivo `local.properties` con `sdk.dir=/ruta/a/Android/Sdk` — ignorado por Git).
3. Ejecuta los tests unitarios y compila el APK:
   - **Windows (PowerShell):**
     ```powershell
     .\gradlew.bat testDebugUnitTest assembleDebug
     ```
   - **macOS / Linux:**
     ```bash
     ./gradlew testDebugUnitTest assembleDebug
     ```
4. Instala el APK en tus Meta Quest 3 conectadas por USB:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

---

## 4. Configuración Inicial en Meta Quest 3

1. Ponte las gafas y abre **Biblioteca de aplicaciones > Orígenes desconocidos > Quest PS5 Remote XR**.
2. La app arranca en el **Menú Cine 3D OpenXR** (puedes cambiar el idioma **ES / EN** arriba a la derecha en cualquier momento).
3. Apunta con el mando Quest y pulsa el gatillo en **Vincular PS5 (Abrir PIN)** (o **Vincular / Ajustes 2D**).
4. En tu PS5, abre **Ajustes > Sistema > Uso a distancia > Vincular dispositivo** para ver el PIN de 8 dígitos.
5. En las Quest 3, pulsa **Vincular nueva PS5 (PIN)** (o **Vincular** en la consola detectada automáticamente) e introduce:
   - La **IP de tu PS5**
   - Tu **PSN Account ID**
   - El **PIN de 8 dígitos** que muestra la PS5
6. Pulsa **Vincular**. Cuando el registro muestre `Vinculación OK`, pulsa **Cine 3D** (arriba a la derecha) para volver al modo inmersivo.
7. Pulsa el gatillo sobre **CONECTAR EN CINE 3D** y ¡a jugar!

---

## 5. Controles

### Mandos Meta Quest 3 Touch Plus

| Mando Quest 3 Touch Plus | PlayStation 5 (DualSense) |
| :--- | :--- |
| **A / B / X / Y** | **✕ (Cruz) / ○ (Círculo) / □ (Cuadrado) / △ (Triángulo)** |
| **Stick Izquierdo / Derecho** | **Joystick Izquierdo / Derecho** |
| **Clic Stick (Izq / Der)** | **L3 / R3** |
| **Grip Izquierdo / Derecho** | **L1 / R1** |
| **Gatillo Izquierdo / Derecho** | **L2 / R2** (analógico) |
| **Mantener Menú (≡) + Mover cualquier Stick** | **Cruceta / D-Pad (↑ ↓ ← →)** |
| **Toque corto en Menú (≡)** | **Clic en Touchpad** (Mapa / Inventario) |
| **Mantener Menú (≡) ≥ 0.4 s** | **Options** (Pausa) |
| **Grip Izquierdo + Grip Derecho + Menú (≡)** | **Abrir / Cerrar HUD Cine 3D** (Tamaño, Curva, Passthrough, Botón PS, Vibración ON/OFF, Desconectar) |

### Mando DualSense por Bluetooth
Empareja tu DualSense desde **Ajustes de Meta Quest > Dispositivos > Bluetooth**: funciona de forma nativa junto a los mandos Quest, incluyendo panel táctil y vibración estéreo. Pulsa **`L1 + R1 + Options`** en el DualSense para mostrar u ocultar el HUD.

---

## 6. Perfiles de Calidad y Recomendaciones

- **Por defecto**: `1080p · 60 FPS · H.265 Ultra (35 Mbps)` — gran nitidez con baja latencia en redes 5 GHz / Wi-Fi 6.
- **Si notas tirones en Wi-Fi saturado**: baja a `1080p · 60 FPS · H.265 Alta (25 Mbps)` o `720p · 60 FPS · H.265 (12 Mbps)`.
- **Calidad máxima (Wi-Fi 6 / 6E + PS5 por cable)**: `1080p · 60 FPS · H.265 Máxima (50 Mbps)`.
- **H.265 HDR (experimental)**: las superficies Android Surface de OpenXR en Quest son SDR, por lo que el modo HDR puede verse lavado. Se recomienda usar **H.265 SDR** (y desactivar HDR en la PS5 si notas colores apagados).

---

## 7. Arquitectura del Proyecto

- `app/src/main/cpp/xr_cinema.cpp` — Motor nativo C++17 OpenXR (`XR_KHR_android_surface_swapchain`, `XR_KHR_composition_layer_cylinder`, `XR_FB_passthrough`, `XR_FB_composition_layer_image_layout`, `XR_FB_composition_layer_settings`, bindings Touch Plus y háptica estéreo con corte de seguridad a los 350 ms).
- `app/src/main/java/com/questps5/remote/protocol/` — Implementación en Kotlin puro del protocolo PS5 Remote Play (`Ps5Discovery`, `Ps5Registration`, `Ps5CtrlClient`, `Secp256k1Ecdh`, `RpCrypt`, `GkCrypt`, `ProtoWire`, `TakionTransport`, `CauchyFec`, `VideoFrameAssembler`, `AudioJitterBuffer`, `ControllerState`, `Ps5Session`).
- `app/src/main/java/com/questps5/remote/media/` — Decodificador de vídeo por hardware `MediaCodec` baja latencia, reproductor de audio Opus (`AudioTrack`) y motor de vibración estéreo (`HapticsEngine`).
- `app/src/main/java/com/questps5/remote/xr/` y `ui/` — Puente JNI, renderizador del HUD 3D con puntero láser e interfaz bilingüe EN/ES (`res/values` + `res/values-es`).

---

## Agradecimientos y Créditos

Todo el código fuente en Kotlin y C++17 de este repositorio ha sido escrito desde cero, sin copiar archivos de código de otras aplicaciones. No obstante, este proyecto no habría sido posible sin la investigación abierta del protocolo, las especificaciones y las librerías de código abierto de los siguientes proyectos y autores:

- **[Chiaki](https://git.sr.ht/~thestr4ng3r/chiaki)** (de Florian Märkl / `thestr4ng3r`) y **[chiaki-ng](https://github.com/streetpea/chiaki-ng)** (de `streetpea` y colaboradores) — Enorme agradecimiento por su trabajo pionero de ingeniería inversa y documentación abierta del protocolo PlayStation 4/5 Remote Play (descubrimiento, registro, transporte Takion v12, esquemas Protobuf, cifrado y formato de eventos DualSense).
- **James S. Plank / [Jerasure](https://github.com/tsuraan/Jerasure)** — Referencia clásica para los códigos de corrección de borrados Cauchy Reed-Solomon sobre $\text{GF}(2^8)$.
- **[Khronos Group — OpenXR y OpenXR Loader for Android](https://github.com/KhronosGroup/OpenXR-SDK-Source)** (Apache 2.0) — Cargador OpenXR (`org.khronos.openxr:openxr_loader_for_android`) y especificaciones `XR_KHR_android_surface_swapchain` y `XR_KHR_composition_layer_cylinder`.
- **Meta Platforms (Extensiones OpenXR para Meta Quest)** — Especificaciones de `XR_FB_passthrough`, `XR_FB_composition_layer_image_layout` y `XR_FB_composition_layer_settings`.
- **AndroidX (`core-ktx`, `appcompat`)** (Google, Apache 2.0), **[Kotlinx Coroutines](https://github.com/Kotlin/kotlinx.coroutines)** (JetBrains, Apache 2.0) y **[JUnit 4](https://junit.org/junit4/)** (EPL 1.0).

---

## Licencia

Publicado bajo licencia [MIT](LICENSE). PlayStation, PS5, DualSense y Meta Quest son marcas registradas de sus respectivos propietarios. Este proyecto es una implementación independiente de código abierto y no está afiliado a Sony Interactive Entertainment ni a Meta Platforms.
