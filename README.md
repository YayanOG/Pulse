<div align="center">

# Pulse (`org.pulse.mesh`)

**Comunicación P2P cifrada sin internet, Walkie-Talkie Opus en tiempo real, malla Bluetooth/Wi-Fi Direct y navegador blindado para Android.**

[![Versión](https://img.shields.io/badge/Versi%C3%B3n-v1.2.1-00E5A3?style=for-the-badge)](https://github.com/YayanOG/Pulse/releases)
[![Licencia](https://img.shields.io/badge/Licencia-GNU%20GPLv3-blue?style=for-the-badge)](LICENSE.txt)
[![Plataforma](https://img.shields.io/badge/Android-API%2021%2B%20(5.0%20a%2017%20%2F%20API%2037)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/YayanOG/Pulse)
[![Base](https://img.shields.io/badge/Fork%20de-Briar%20Project%20%2F%20Bramble-65A30D?style=for-the-badge)](https://briarproject.org)
[![Privacidad](https://img.shields.io/badge/Cero%20Servidores-Sin%20Telemetr%C3%ADa-0F172A?style=for-the-badge)](PRIVACY.md)

</div>

> **Atribución y Licencia (GNU GPLv3):** **Pulse** es un **fork independiente de código abierto** basado en **[Briar Project](https://briarproject.org)** ([código fuente original](https://code.briarproject.org/briar/briar)) y su protocolo criptográfico **Bramble**. Todo el mérito de la base de mensajería cifrada P2P, sincronización resiliente y red Tor pertenece al equipo de **Briar Project**. Pulse **no está afiliado oficialmente** a Briar Project y se distribuye íntegramente bajo la licencia **GNU General Public License v3.0 (GPLv3)** con código fuente abierto en este repositorio.

---

## ¿Qué es Pulse?

**Pulse** conserva la privacidad extrema, el cifrado de extremo a extremo y la compatibilidad con los protocolos de **Briar** (mensajes privados, grupos privados, foros, blogs y vinculación presencial por QR sin internet), y añade sobre esa base una capa de **red malla multipunto (`Pulse Mesh`)**, **voz Opus en tiempo real**, **videos comprimidos en el dispositivo** y un **navegador web blindado con proxy local** capaz de compartir acceso a internet entre teléfonos cercanos por **Bluetooth Classic EDR, BLE L2CAP CoC y Wi-Fi Direct**.

**Sin cuentas telefónicas. Sin correos. Sin servidores centrales. Sin telemetría.**

---

## Arquitectura del Sistema

```mermaid
flowchart TB
    subgraph UI["Interfaz Android (Briar + Pulse UI)"]
        CHAT["Chats 1:1 y Grupos Privados<br/>Texto, Fotos, Videos MP4 y Voz"]
        PTT["Walkie-Talkie 1:1 &amp; Sala Grupal<br/>Floor Control + PTT / Manos Libres"]
        BROWSER["Pulse Red / Navegador<br/>WebView Blindado + Favoritos + .mht Offline"]
        BASE["Estación Base Comunitaria<br/>Gateway + Caché + Cuotas"]
    end

    subgraph MEDIA["Motores Multimedia y Escudo"]
        OPUS["PulseOpusCodec + AudioEngine<br/>Opus 8/12/16 kbps @ 48 kHz Out + DTX/FEC"]
        VCOMP["PulseVideoCompressor<br/>H.264 + AAC 240p/360p/480p (<=24 KiB chunks)"]
        SHIELD["PulseShieldEngine (3 Capas)<br/>AdGuard DNS + 10,700+ Dominios + CSS/JS"]
        PROXY["PulseLocalHttpProxy (127.0.0.1)<br/>Keep-Alive + Caché Disco + Firewall LAN"]
    end

    subgraph TRANSPORT["Capa de Transporte Dual (Cero Servidores Centrales)"]
        BRAMBLE["Núcleo Bramble (Briar Project)<br/>Bluetooth RFCOMM + Wi-Fi LAN + Tor + USB/SD"]
        MESH["PulseMeshCoordinator + MultipathRouter<br/>Bluetooth Classic EDR + BLE L2CAP CoC + Wi-Fi Direct Turbo + DTN"]
    end

    CHAT --> BRAMBLE
    CHAT --> VCOMP --> BRAMBLE
    PTT --> OPUS --> MESH
    OPUS -.Respaldo Burst.-> BRAMBLE
    BROWSER --> SHIELD --> PROXY --> MESH
    BASE --> PROXY
    BASE --> MESH
```

---

## Funciones Principales

### 1. Mensajería P2P Sin Internet (Bluetooth Puro, Wi-Fi Local, Tor y Medios Extraíbles)
* **Vinculación presencial por código QR sin internet:** Dos dispositivos cercanos intercambian claves criptográficas directamente por Bluetooth o Wi-Fi local sin depender de servidores ni operadoras.
* **Bluetooth puro en Android modernos (API 21–36 / Android 5 a 16):** Mantiene conectividad confiable incluso en dispositivos donde el sistema oculta la dirección MAC local (`PROP_ADDRESS` vacío), resolviendo pares vinculados/descubiertos y coexistiendo con los canales de malla de Pulse sin colisiones de sockets.
* **Wi-Fi local (LAN) y P2P sin salida a internet:** Detección moderna mediante `ConnectivityManager` (`NetworkCallback` + `LinkProperties`) compatible con redes Wi-Fi aisladas sin internet.
* **Respaldo global vía Tor:** Cuando hay internet disponible, sincroniza mensajes de forma anónima a través de la red Tor integrada, compatible también con clientes Briar clásicos en mensajería de texto, grupos privados, foros y blogs.

### 2. Walkie-Talkie 1 a 1 y Voz Grupal con Control de Turno (Opus)
* **Motor de voz Opus (`MediaCodec` `audio/opus`) a 8 / 12 / 16 kbps mono:**
  * Decodificación nativa a **48,000 Hz** sincronizada dinámicamente con `AudioTrack` (`INFO_OUTPUT_FORMAT_CHANGED`) para reproducción natural, limpia y a velocidad real.
  * **DTX (Transmisión Discontinua):** detector de actividad vocal por energía (VAD) que suprime silencios para ahorrar batería y ancho de banda Bluetooth.
  * **FEC:** corrección de errores hacia adelante y respaldo automático IMA-ADPCM.
* **Walkie-Talkie 1 a 1:** Botón de **Mantén para hablar (PTT)**, modo **Manos libres**, **Silenciar** y **Altavoz**.
* **Voz Grupal Administrada (Floor Control):** Cola ordenada de turnos para hablar en grupos privados con controles de moderación para el administrador (*Quitar turno* y *Silenciar todos*).

### 3. Navegador Blindado ("Pulse Red / Navegador") y Malla Multipunto
* **Proxy Loopback (`127.0.0.1`) en `WebView`:** Enruta peticiones HTTP/HTTPS a través de un par vecino que comparta internet usando **Bluetooth Classic EDR (RFCOMM)**, **BLE L2CAP CoC** o **Wi-Fi Direct Turbo** mediante túneles TCP/TLS ciegos multiplexados y comprimidos con **Deflate**.
* **RAID 0 + Failover:** Divide descargas por rangos (`Range: bytes=...`) entre múltiples nodos disponibles, priorizando Estaciones Base comunitarias (75–85 %) con conmutación automática ante fallos.
* **Escudo de 3 Capas + AdGuard DNS:**
  1. **AdGuard DNS** (DNS-over-HTTPS `dns.adguard-dns.com` con respaldo `94.140.14.14` / `94.140.15.15`).
  2. **Motor local (`PulseShieldEngine`)** con más de **10,700** dominios de rastreadores/anuncios bloqueados localmente.
  3. **Modos de ahorro:** *Escudo Estándar*, *Ahorro Malla* (difiere medios pesados en enlaces lentos) y *Lectura Pura* (extrae solo texto limpio).
* **Favoritos y Copias Offline (`.mht`):** Guarda páginas web completas localmente (`saveWebArchive`) para consultarlas sin conexión, sin tráfico en segundo plano.
* **Rotación y Pantalla Completa:** Preserva pestaña, URL, reproducción de video y pantalla completa al girar entre vertical y horizontal.

### 4. Galería Unificada (Fotos y Videos Comprimidos en el Dispositivo)
* Un único botón de **Galería** en la barra de escritura permite elegir **fotos y videos** desde el selector del dispositivo.
* Los **videos** se transcodifican localmente con `MediaCodec` (H.264 + AAC en perfiles **240p / 360p / 480p**) y se envían fragmentados en bloques `<= 24 KiB` compatibles con Bramble, con reproductor integrado (`PulseVideoPlayerActivity`).

### 5. Servidor Comunitario ("Estación Base") y Cortafuegos LAN
* Convierte un dispositivo con conexión y energía estable en un nodo voluntario comunitario con límites configurables de **velocidad máxima (Mbps)**, **cuota diaria (GB)**, **apagado por batería mínima** y **caché compartida en disco**.
* **Aislamiento estricto de red local (`PrivateNetworkFirewall`):** Bloquea peticiones hacia direcciones privadas (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16` y link-local) para proteger la red doméstica o corporativa del nodo que comparte internet.

### 6. Seguridad, Privacidad y Gestión Adaptativa de Batería
* **Base de datos cifrada local:** Almacenamiento cifrado en el dispositivo, bloqueo de capturas de pantalla (`FLAG_SECURE`) configurable y modo opcional de acceso automático cifrado por hardware con **Android Keystore** resistente a fallos transitorios de OEMs.
* **Escaneo BLE adaptativo:** Ciclos `SCAN_MODE_LOW_POWER` en segundo plano o batería para reducir consumo energético, escalando a `SCAN_MODE_BALANCED` solo cuando la app está activa o conectada como Estación Base.
* **Cero telemetría y diagnósticos sanitizados:** Desactivado cualquier envío automático de informes de fallos hacia servidores externos (`DevReporterImpl` neutralizado); registros locales sin nombres de contacto, MACs ni IPs.

### Novedades de Pulse v1.2.1 (Android 5.0 a 17 / API 37)
* **Bluetooth puro resiliente en Android 10–17 (API 29–37):**
  * Eliminado el bloqueo mutuo entre el escáner BLE y las sesiones Bramble (`yieldedForBrambleSync`), preservando el escáner `SCAN_MODE_BALANCED` entre cambios de `PowerTier` con reintento automático tras la ventana anti-throttle de 6.5 s.
  * Puente directo **`Bramble-over-PulseMesh` autenticado por `AuthorId` (`__pulse_bramble_direct__`)** con `soTimeout` de 60 s, limpieza en `BluetoothConnectionLimiter` y protección contra envenenamiento de caché negativa cuando el plugin Bluetooth aún no está `ACTIVE` (no depende de `PROP_UUID` sincronizado ni de reflexión MAC).
  * Coexistencia simétrica BLE L2CAP CoC ↔ Classic EDR RFCOMM sin degradar enlaces activos ni cerrar túneles en uso, watchdog de handshake de 12 s y `TunnelSocket.shutdownOutput()` con half-close real.
  * Solicitud guiada de permisos de Bluetooth cercano (`BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE`) en Android 12–17 (corrigiendo la trampa del interruptor premarcado en *Transportes*) y recepción correcta (`RECEIVER_EXPORTED`) de broadcasts del sistema emitidos por `com.android.bluetooth` (UID 1002), Wi-Fi y Wi-Fi Direct.
* **Llamadas en vivo 1:1 / grupales 3+ nodos y Walkie-Talkie Opus:**
  * Mezclador PCM multi-hablante (`PulsePcmMixer`) con limitador *soft-knee*, reenvío en estrella `TTL = 1 -> 0` re-cifrado por enlace (audio + señalización `JOIN`/`LEAVE`) con aislamiento estricto de llamadas 1:1 y `PulseJitterBuffer` ampliado (64 frames / 900 ms).
  * Inmunidad al desfase de reloj offline en el respaldo Bramble (`PulseVoiceSyncClientImpl` usa la hora local de recepción), VAD afinado (`-48 dBFS` + 15 frames de calentamiento AGC), reenvío inmediato de señales al completar handshake y reintento de `SIGNAL_CALL_ANSWER`.
* **Estabilidad, persistencia DTN/Multimedia y red offline:**
  * Detección de Wi-Fi LAN sin salida a internet en apagones (`AndroidNetworkManager`), validación SSRF en cada salto de redirección (`PulseMultipathRouter`), persistencia de videos y bundles DTN con limpieza automática (`CleanupTimer`) y ensamblaje en streaming de bajo consumo de RAM.
  * Compatibilidad Android 13–17 con `Notification.CallStyle` y acciones reales en pantalla bloqueada, promoción segura de micrófono en primer plano, permisos runtime `POST_NOTIFICATIONS` / `ACCESS_LOCAL_NETWORK` (API 37), validación canónica en el reproductor de video y purga de diagnósticos locales al cerrar sesión o activar pánico.

---

## Casos de Uso Reales

| Escenario | Cómo marca la diferencia Pulse |
| :--- | :--- |
| **Emergencias y desastres naturales** | Cuando caen las torres celulares y el internet fijo, equipos de rescate y vecinos pueden vincularse cara a cara por QR y coordinarse por chat, fotos, video comprimido y Walkie-Talkie por Bluetooth puro y Wi-Fi Direct. |
| **Apagones o censura de red** | Si un solo teléfono logra acceso intermitente o satelital, puede activar **Compartir Internet / Estación Base** para que otros dispositivos cercanos consulten información vital con el navegador blindado a través de Bluetooth o Wi-Fi Direct sin exponer su red local. |
| **Zonas rurales, montaña y altamar** | Comunicación cifrada de voz tipo radio (Walkie-Talkie Opus a 8–16 kbps) y mensajería grupal sin cobertura móvil ni consumo de datos. |
| **Eventos masivos y protestas** | Cuando las antenas celulares se saturan, la malla P2P local mantiene grupos privados y avisos funcionando entre dispositivos cercanos. |
| **Equipos de campo y privacidad estricta** | Cero servidores centrales, cero números de teléfono, cifrado extremo a extremo heredado de Briar/Bramble y bloqueo `FLAG_SECURE` contra capturas. |

---

## Compilación desde el Código Fuente

Requisitos: **JDK 17** y **Android SDK (API 37)**.

```bash
# Ejecutar pruebas unitarias
./gradlew :briar-android:testOfficialDebugUnitTest

# Compilar APK oficial
./gradlew :briar-android:assembleOfficialRelease
```

---

## Créditos, Atribución a Briar Project y Licencia (GNU GPLv3)

* **Basado en Briar Project:** Pulse es un proyecto derivado (fork) construido sobre la arquitectura y código fuente de **[Briar Project](https://briarproject.org)** (`https://code.briarproject.org/briar/briar`) y las librerías **Bramble**.
* **Reconocimiento:** Agradecemos profundamente a los autores y colaboradores de **Briar Project** por crear uno de los sistemas de mensajería descentralizada más sólidos y auditados del software libre.
* **Descargo de responsabilidad:** Pulse es mantenido de forma independiente por la comunidad de `YayanOG/Pulse` y **no está avalado ni afiliado oficialmente** con Briar Project.
* **Licencia GNU GPLv3:** Todo el código fuente de este repositorio se publica bajo los términos de la **GNU General Public License v3.0** ([ver LICENSE.txt](LICENSE.txt)). Cualquier modificación o redistribución binaria debe mantener esta misma licencia y ofrecer acceso íntegro al código fuente correspondiente.
* **Política de Privacidad:** Consulta [PRIVACY.md](PRIVACY.md) y la guía de uso en [GUIA_USUARIO.md](GUIA_USUARIO.md).
