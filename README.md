# Pulse (`org.pulse.mesh`) — v1.0.1

**Pulse** es un fork completo de código abierto basado en **Briar Project** y el protocolo **Bramble**, bajo licencia **GNU GPLv3**.

Conserva compatibilidad total con la mensajería, contactos cercanos/QR y remotos (`briar://` y `pulse://`), grupos privados, foros y blogs de Briar original, y añade una capa de red mesh de largo alcance (**Pulse WAN**) junto con un navegador blindado sin servidores centrales ni telemetría:

* **Enrutamiento Multipath RAID (`PulseMultipathRouter`) + Descubrimiento sin Emparejar:**
  * Descubrimiento automático mediante **BLE Advertising + canales BLE L2CAP CoC** (`PulseBluetoothTransport`) y **RFCOMM clásico** con UUID dedicado exclusivo de Pulse (aislado del handshake de Briar), además de **Wi-Fi Direct Turbo (`PulseWifiDirectTransport`)**.
  * Proxy local transparente en loopback `127.0.0.1` (`PulseLocalHttpProxy`) conectado a `WebView` mediante `androidx.webkit.ProxyController` para navegar con cookies, redirecciones y formularios POST a través de túneles TLS ciegos de extremo a extremo.
* **Mula de Datos DTN (`PulseDtnManager`):** Peticiones diferidas cifradas cuando no existe ruta en tiempo real.
* **Servidor Comunitario Voluntario ("Modo Estación Base"):** Servicio persistente `connectedDevice` con prioridad 80 % en el RAID, Almacén Local configurable (1 GB–10 GB), límites de velocidad/datos/batería, estadísticas en vivo cada 2 s y cortafuegos estricto contra IPs privadas/LAN (`PrivateNetworkFirewall`).
* **Navegador Blindado ("Pulse Red / Navegador") con Escudo de 3 Capas + AdGuard DNS:**
  * **AdGuard DNS (DoH `https://dns.adguard-dns.com/dns-query` + respaldo `94.140.14.14` / `94.140.15.15`)** activo por defecto en el Navegador y Estación Base.
  * **Motor local (`PulseShieldEngine`)** con **10,702** dominios raíz open-source y reglas de URL, **filtrado cosmético CSS/JS (`MutationObserver`)**, modos **Escudo Estándar**, **Ahorro Malla** (toca un recuadro para cargar imagen) y **Lectura Pura (Brotli/Zstd)**.
  * **Pantalla Completa real (`⛶`)** con modo inmersivo `WindowInsetsControllerCompat`, soporte HTML5 de video (`onShowCustomView`) y **botón flotante discreto y arrastrable en esquina** para salir con un toque.
  * **Motor de video adaptativo:** YouTube AV1/VP9/AVC1-SD + Opus, selección SD en streams HLS `.m3u8` y bloqueo de autoplay en redes sociales.
* **Seguridad y Privacidad:**
  * Interruptor dinámico de capturas de pantalla (`FLAG_SECURE`, desactivado por defecto).
  * Opción **"Cómo entrar a Pulse"** (*Acceso automático* cifrado por hardware en **Android Keystore** vs. *Exigir contraseña siempre*).
  * Sin telemetría ni envío de reportes a servidores externos (ver [PRIVACY.md](PRIVACY.md)).

👉 Consulta la guía completa paso a paso en español en [GUIA_USUARIO.md](GUIA_USUARIO.md).
