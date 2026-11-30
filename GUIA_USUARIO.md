# Guía de Usuario de Pulse (`org.pulse.mesh`) — v1.1.0

¡Bienvenido a **Pulse v1.1.0**! Esta guía explica de forma clara cómo funciona la aplicación, las novedades de `v1.1.0` y cómo usar todas sus funciones entre dos o más teléfonos.

---

## 1. ¿Qué es Pulse y cómo funciona?

**Pulse** es una aplicación gratuita de código abierto (licencia **GNU GPLv3**) construida sobre **Briar Project** y **Bramble**.

Permite que teléfonos cercanos **chateen sin internet** mediante Bluetooth y Wi-Fi Direct —incluyendo notas de voz tipo **Walkie-Talkie**, **llamadas grupales por turnos** y **videos comprimidos**— y, cuando al menos un dispositivo tiene acceso a internet, **comparta su conexión de forma cifrada** mediante **Bluetooth Classic EDR + BLE** o **Wi-Fi Direct** usando el proxy local transparente en `127.0.0.1`, sin servidores centrales ni telemetría.

---

## 2. Novedades y funciones principales en Pulse v1.1.0

### A. Contactos por QR y Chats por Bluetooth Puro (Sin Internet)
* **Modo Avión + Bluetooth encendido:** Se eliminaron los bloqueos y colisiones entre el transporte malla de Pulse y el protocolo Bramble de Briar. Ahora puedes agregar contactos cercanos por **código QR** y enviar mensajes de chat **sin Wi-Fi ni datos móviles**, exactamente igual que Briar original.
* **Coexistencia automática:** Al abrir el flujo de QR o sincronizar mensajes de Briar por Bluetooth, Pulse pausa temporalmente su escaneo/túneles auxiliares hasta finalizar el intercambio.

### B. Navegador Blindado de Alta Velocidad por Bluetooth y Rotación Estable
Dentro del menú lateral abre **Pulse Red / Navegador**:
* **Rotación sin recargas:** Al girar el teléfono entre vertical y horizontal (por ejemplo viendo un video), **la pestaña, la URL, el video y la pantalla completa permanecen intactos** sin recargar la página ni regresar a Contactos.
* **Turbo Bluetooth Classic EDR + Multiplexado:** Prioriza **RFCOMM EDR** sobre un socket multiplexado persistente con buffers de **32–64 KB**, control de flujo por ventana deslizante (**256 KB**), compresión **Deflate**, **HTTP Keep-Alive**, límite de streams simultáneos y caché local en disco para navegar mucho más rápido por Bluetooth.
* **Favoritos y Copias Offline (`☆` / `★▾`):**
  * Pulsa **`☆`** junto a la barra de direcciones para guardar o quitar una página en tus marcadores locales (accesibles como accesos rápidos debajo de los chips sin gastar red en segundo plano).
  * Pulsa **`★▾`** para abrir la lista de **Favoritos y Páginas Offline** o usar **`Guardar página actual offline`** (`saveWebArchive` en formato `.mht`) y leerla después incluso sin conexión.
* **Escudo 3 Capas + AdGuard DNS + Pantalla Completa (`⛶`):**
  * **AdGuard DNS (DoH + respaldo estándar)**, **10,702** dominios locales en `PulseShieldEngine`, filtrado cosmético CSS/JS, modos **Escudo Estándar / Ahorro Malla / Lectura Pura** y botón **`⛶`** con salida flotante **`✕`**.

### C. Envío de Videos en Chats Privados y Grupos
* Dentro de cualquier chat privado o grupo privado, pulsa el icono de **cámara de video** en la barra superior (`Enviar video`).
* **Compresión automática en el dispositivo:** Pulse transcodifica el video con `MediaCodec` (H.264 + AAC) según tu perfil (**240p Eco**, **360p Ligero Malla** por defecto o **480p Estándar**) mostrando el progreso, lo envía fragmentado de forma segura por Bluetooth/malla/Tor y permite reproducirlo con un toque en `PulseVideoPlayerActivity` sin romper la compatibilidad con clientes Briar originales.

### D. Walkie-Talkie 1 a 1 y Voz Grupal Opus Administrada
* **Ultra bajo consumo con Opus (`MediaCodec` `audio/opus`):** Codificación en **8, 12 o 16 kbps mono**, **DTX** (no transmite paquetes durante silencios) y **FEC** (corrección de errores).
* **Walkie-Talkie 1 a 1:** En chats privados pulsa el icono de **micrófono** para abrir el panel con **Mantén para hablar** (Push-to-Talk), **Manos libres**, **Silenciar** y **Altavoz**.
* **Llamada Grupal con Control de Turno (Floor Control):** En **Grupos privados** pulsa el icono de **auriculares/voz grupal** para ver quién tiene la palabra, los participantes conectados y la cola de turnos, pulsar **Pedir / Tomar la palabra** y —si eres administrador del grupo— usar **Admin: Quitar turno** y **Admin: Silenciar todos**.

### E. Optimización de Batería y Configuración Completa de Pulse
En **Configuración > Pulse (Malla, Rendimiento y Audio)** puedes ajustar sin perder ninguna opción clásica de Briar:
1. **Batería y Escaneo Malla (BLE):** Perfil (*Automático*, *Ahorro Extremo*, *Rendimiento / Estación Base*) y ahorro automático con `SCAN_MODE_LOW_POWER` por ciclos cuando el teléfono no está cargando.
2. **Bluetooth y Rendimiento de Túnel:** Priorizar Classic EDR, compresión Deflate en túnel y concurrencia máxima Bluetooth (2–4 streams).
3. **Navegador, AdGuard DNS y Favoritos:** Bloqueador AdGuard DNS, límite de caché en disco (50–300 MB), vaciar caché y limpiar copias offline.
4. **Voz Opus:** Calidad **8 / 12 / 16 kbps**, DTX/FEC y altavoz por defecto.
5. **Videos en Chats:** Perfil de compresión (**240p / 360p / 480p**) y recepción automática.

---

## 3. Cómo instalar y probar `Pulse v1.1.0`

1. Descarga **`Pulse-v1.1.0.apk`** desde la **Release `v1.1.0`** de `YayanOG/Pulse` e instálalo sobre tu instalación actual (conserva tu cuenta, contraseña y contactos).
2. **Prueba QR/Chat sin Internet:** Pon dos teléfonos con Pulse v1.1.0 en **Modo Avión** y enciende únicamente **Bluetooth**. En **Contactos > `+` > Agregar contacto cercano** escanea los códigos QR y envía mensajes de texto, videos o audio Walkie-Talkie directamente por Bluetooth.
3. **Prueba Navegador y Favoritos por Malla:** En el Teléfono A (con Wi-Fi o datos) activa **Compartir Internet** o **Estación Base**. En el Teléfono B (solo Bluetooth) abre **Pulse Red / Navegador**, carga una página, guárdala con **`☆`** / copia offline y gira la pantalla para comprobar que no se reinicia ni recarga.
