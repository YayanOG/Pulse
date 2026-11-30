# Pulse (`org.pulse.mesh`) — v1.1.0

**Pulse** es un fork completo de código abierto basado en **Briar Project** y el protocolo **Bramble**, bajo licencia **GNU GPLv3**. Cero servidores centrales en la nube y cero telemetría.

Conserva compatibilidad total con la mensajería cifrada, contactos cercanos/QR y remotos (`briar://` y `pulse://`), grupos privados, foros y blogs de Briar original, e incorpora **Pulse WAN**, navegador blindado optimizado por Bluetooth, multimedia en chats, voz Opus de ultra bajo consumo y gestión adaptativa de batería:

* **Contactos por QR y Mensajería por Bluetooth sin Internet (Corregido en v1.1.0):**
  * Plugin `AndroidBluetoothPlugin` habilitado por defecto (`PREF_PLUGIN_ENABLE = true`), permisos Android 12–15 (`BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`), descubrimiento y semilla de vinculados seguros, y pausa estricta/cesión automática de `PulseBluetoothTransport` y `PulseWifiDirectTransport` durante `KeyAgreement`, intercambio de contactos y sincronización Bramble para que dos teléfonos en **Modo Avión + solo Bluetooth** agreguen contactos por QR y sincronicen mensajes de forma confiable.
* **Túnel Bluetooth Classic EDR + Multiplexado Persistente:**
  * Prioriza **Bluetooth Classic EDR (RFCOMM)** para transferencia masiva con respaldo y descubrimiento rápido por **BLE L2CAP CoC**.
  * Multiplexado persistente en un único socket con buffers de **32–64 KB**, control de flujo por ventana deslizante (`FRAME_WINDOW_UPDATE`, 256 KB), compresión **Deflate** a nivel de túnel, **HTTP/1.1 Keep-Alive**, caché local en disco (`PulseProxyDiskCache`) y límite configurable de streams concurrentes por Bluetooth (`PulseLocalHttpProxy` + `PulseMultipathRouter`).
* **Navegador Blindado ("Pulse Red / Navegador"):**
  * **Giro de pantalla intacto:** `NavDrawerActivity` conserva `android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"` y `PulseBrowserFragment` preserva la instancia de `WebView`, la URL actual, la reproducción multimedia y el estado de pantalla completa al rotar.
  * **Favoritos y Copias Offline (`☆` / `★▾`):** Marcadores persistidos localmente sin consumo en segundo plano, barra rápida de favoritos y guardado de archivo web offline (`saveWebArchive` en `.mht`) gestionado por `PulseBookmarkManager`.
  * **Escudo de 3 Capas + AdGuard DNS:** **AdGuard DNS (DoH `https://dns.adguard-dns.com/dns-query` + respaldo `94.140.14.14` / `94.140.15.15`)**, motor local (`PulseShieldEngine`) con **10,702** dominios raíz y filtrado cosmético CSS/JS, modos **Escudo Estándar / Ahorro Malla / Lectura Pura**, pantalla completa real (`⛶`) y motor de video adaptativo.
* **Videos en Chats Privados y Grupos (`PulseVideoCompressor` + `PulseMediaManager`):**
  * Compresión en el dispositivo vía `MediaCodec` (H.264 + AAC, perfiles **240p Eco / 360p Ligero Malla / 480p Estándar**) y envío fragmentado compatible con los límites de Bramble (`<= 24 KiB` por bloque) sin romper chats con clientes Briar clásicos, con barra de progreso y reproductor integrado (`PulseVideoPlayerActivity`).
* **Voz Opus de Bajo Consumo: Walkie-Talkie 1 a 1 y Llamadas Grupales Administradas:**
  * Motor de voz basado en `MediaCodec` **`audio/opus`** (con respaldo ADPCM automático) a **8 / 12 / 16 kbps mono** con **DTX** (ahorro de silencios) y **FEC**.
  * **Walkie-Talkie 1 a 1:** Panel integrado en chats privados con **Mantén para hablar (PTT)**, modo **Manos libres**, **Silenciar** y **Altavoz**.
  * **Voz Grupal con Control de Turno (Floor Control):** Panel de sala de voz en Grupos Privados con cola de turnos, indicador en vivo de quién habla, lista de participantes y controles de administrador (*Quitar turno* / *Silenciar todos*).
* **Optimización de Batería y Configuración Dedicada de Pulse:**
  * Escaneo BLE adaptativo por ciclos (`SCAN_MODE_LOW_POWER` en segundo plano/batería; `SCAN_MODE_BALANCED` solo en primer plano o enchufado en modo Estación Base), bucles orientados a eventos sin *busy-wait* (`PulseBatteryManager`), y sección **"Pulse (Malla, Rendimiento y Audio)"** en *Configuración* conservando todas las opciones de Briar.
* **Mula de Datos DTN, RAID 0 y Servidor Comunitario ("Estación Base"):**
  * Sincronización diferida cifrada, particionado RAID multipunto y modo Estación Base con cortafuegos LAN (`PrivateNetworkFirewall`).

👉 Consulta la guía completa paso a paso en español en [GUIA_USUARIO.md](GUIA_USUARIO.md).
