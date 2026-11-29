# Política de Privacidad de Pulse / Privacy Policy (`org.pulse.mesh`)

**Última actualización / Last updated:** 2026-11-29  
**Repositorio / Repository:** https://github.com/YayanOG/Pulse

---

## Español

### 1. Arquitectura local sin servidores propios
Pulse es una aplicación de código abierto (licencia **GNU GPLv3**) basada en Briar Project y el protocolo P2P Bramble.
* **Cero servidores propios:** Pulse **no** opera servidores centrales, bases de datos en la nube, sistemas de analítica ni servicios de telemetría.
* **Mensajería cifrada de extremo a extremo:** Tus mensajes, contactos, grupos, foros y blogs se almacenan cifrados únicamente en tu dispositivo y se sincronizan directamente entre pares (Bluetooth, Wi-Fi Direct, red local o Tor).
* **Sin envío automático de informes a Briar:** Pulse deshabilita por completo el envío de reportes de fallos o comentarios hacia los servidores onion de Briar. Cualquier reporte solo puede compartirse de forma voluntaria y manual en https://github.com/YayanOG/Pulse/issues.

### 2. Túneles de Internet compartido ("Pulse Red") y Estación Base
* **Túneles TCP/TLS ciegos:** Cuando navegas a través de otro teléfono o de un Servidor Comunitario (Estación Base), el tráfico HTTPS va cifrado de extremo a extremo desde tu dispositivo hasta el sitio web de destino. El nodo puente únicamente transporta bytes cifrados TCP y DNS sin poder descifrar tus páginas ni cookies.
* **Cortafuegos LAN estricto (`PrivateNetworkFirewall`):** Todo nodo que comparte internet bloquea automáticamente conexiones hacia redes locales privadas (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, CGNAT, link-local e IPv6 privado/local).

### 3. Resolución DNS opcional con AdGuard DNS
* **Activo por defecto (configurable):** Para bloquear publicidad y rastreadores en origen tanto en el Navegador como en el Servidor Comunitario, Pulse utiliza por defecto los servidores públicos gratuitos de **AdGuard DNS** mediante DNS-over-HTTPS (`https://dns.adguard-dns.com/dns-query`) y respaldo estándar (`94.140.14.14`, `94.140.15.15`, IPv6 `2a10:50c0::ad1:ff` / `2a10:50c0::ad2:ff`).
* **Control total del usuario:** Puedes desactivar AdGuard DNS en cualquier momento desde el chip **AdGuard DNS** en *Pulse Red / Navegador* o en **Configuración > Seguridad**.

### 4. Acceso Automático y Almacenamiento Local
* Si eliges **"Exigir contraseña siempre"** (modo por defecto), tu contraseña nunca se guarda en el dispositivo.
* Si eliges **"Acceso automático"**, la clave de desbloqueo se cifra localmente con una clave AES-256-GCM no exportable dentro del hardware **Android Keystore** de tu teléfono y se elimina inmediatamente al cerrar sesión manualmente o volver al modo de contraseña forzosa.

### 5. Permisos del dispositivo
Los permisos de Bluetooth (`BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE`), Dispositivos cercanos (`NEARBY_WIFI_DEVICES`), Ubicación (en Android < 13) y Cámara (solo para escanear códigos QR) se utilizan exclusivamente de forma local para descubrir pares cercanos y vincular contactos sin intermediarios.

---

## English

### 1. Local Zero-Server Architecture
Pulse is free and open-source software (**GNU GPLv3**), forked from Briar Project and the Bramble P2P protocol.
* **No central servers:** Pulse operates no proprietary servers, cloud accounts, analytics, or telemetry pipelines.
* **End-to-end encrypted data:** Contacts, messages, groups, forums, and blogs remain encrypted locally on your device and sync peer-to-peer (Bluetooth, Wi-Fi Direct, LAN, or Tor).
* **No telemetry or crash uploads to Briar:** Automatic uploads to Briar Project's reporting servers are completely disabled. Feedback is strictly voluntary via https://github.com/YayanOG/Pulse/issues.

### 2. Mesh Internet Sharing & Community Servers
* **Blind TCP/TLS tunnels:** When browsing through a neighbor phone or Community Server (Base Station), HTTPS traffic remains encrypted end-to-end between your browser and the destination website.
* **Strict LAN Firewall (`PrivateNetworkFirewall`):** Relay nodes strictly block private, loopback, CGNAT, and link-local IP ranges so shared internet never exposes the volunteer's local network.

### 3. Optional AdGuard DNS Filtering
* Enabled by default to block ads and trackers at DNS level via public **AdGuard DNS-over-HTTPS** (`https://dns.adguard-dns.com/dns-query`) with standard fallback (`94.140.14.14`, `94.140.15.15`, IPv6 `2a10:50c0::ad1:ff` / `2a10:50c0::ad2:ff`).
* You can toggle AdGuard DNS on or off anytime in *Pulse Net / Browser* or *Settings > Security*.

### 4. Credential Storage (Android Keystore)
* **Always require password (default):** Your passphrase is never stored.
* **Automatic access (optional):** Your passphrase is encrypted locally using a non-exportable AES-256-GCM key backed by this device's **Android Keystore** hardware, and wiped immediately on manual sign-out or switching back to forced-password mode.
