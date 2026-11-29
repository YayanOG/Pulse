# Pulse (`org.pulse.mesh`)

**Pulse** es un fork completo de código abierto basado en **Briar Project** y el protocolo **Bramble**, bajo licencia **GNU GPLv3**.

Conserva compatibilidad total con la mensajería, grupos privados, foros y blogs de Briar original, y añade una capa de red mesh de largo alcance (**Pulse WAN**) con:

* **Enrutamiento Multipath RAID 0 / RAID 5 (`PulseMultipathRouter`)** sobre Bluetooth puro (RFCOMM/BLE) y Wi-Fi Direct automático ("Modo Turbo") con túneles TCP/TLS ciegos de extremo a extremo.
* **Mula de Datos DTN (`PulseDtnManager`)** para peticiones diferidas cifradas cuando no existe ruta en tiempo real.
* **Servidor Comunitario Voluntario ("Modo Estación Base")** con prioridad 75 %-85 % en el RAID, Almacén Local configurable (1 GB–10 GB), límites de velocidad/datos/batería y firewall estricto contra IPs privadas/LAN.
* **Navegador Blindado ("Pulse Red / Navegador")** estilo Brave con bloqueo en origen, limpieza de rastreadores, 3 modos de ahorro (incluyendo Lectura Pura con Brotli/Zstd) y motor de video adaptativo (YouTube AV1/VP9/AVC1+Opus, HLS `.m3u8` SD y bloqueo de reproducción automática en redes sociales).
* **Control dinámico de capturas de pantalla (`FLAG_SECURE`)** configurable en *Configuración > Seguridad* (desactivado por defecto).

👉 Consulta la guía completa paso a paso en español en [GUIA_USUARIO.md](GUIA_USUARIO.md).
