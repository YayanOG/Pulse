# Guía de Usuario de Pulse (`org.pulse.mesh`) — v1.0.1

¡Bienvenido a **Pulse**! Esta guía explica de forma simple y sin tecnicismos cómo funciona la aplicación, qué herramientas incluye y cómo probarla entre dos teléfonos paso a paso.

---

## 1. ¿Qué es Pulse y cómo funciona?

**Pulse** es una aplicación gratuita de código abierto (licencia **GNU GPLv3**) construida sobre la base segura de **Briar Project**.

En palabras sencillas, Pulse permite que varios teléfonos cercanos se ayuden entre sí para **chatear sin internet** y, cuando al menos uno de ellos tiene conexión (Wi-Fi o datos móviles), **compartir ese internet de forma segura y privada con los demás** usando únicamente **Bluetooth (BLE L2CAP + RFCOMM)** o **Wi-Fi Direct**.

* **100 % compatible con Briar original:** Puedes agregar contactos cercanos por código QR / Bluetooth o a distancia (`briar://` y `pulse://`) y chatear en mensajes privados, grupos, foros y blogs sin conflictos de radio.
* **Sin servidores centrales ni espías:** No hay ningún servidor privado intermedio en la nube. Todo viaja cifrado de extremo a extremo entre tu teléfono y las páginas reales de internet mediante un proxy local en `127.0.0.1` conectado a túneles TCP/TLS ciegos: el teléfono que presta internet **no puede ver qué páginas visitas ni leer tus datos HTTPS**.

---

## 2. Funciones principales de Pulse v1.0.1

### A. Descubrimiento sin emparejar + Internet por Bluetooth y Wi-Fi Direct ("Modo Turbo")
* **Descubrimiento automático sin emparejar:** En `v1.0.1`, dos teléfonos con Pulse abierto se descubren automáticamente por **BLE Advertising + canales directos BLE L2CAP CoC** (además de RFCOMM clásico para dispositivos emparejados), codificando en el anuncio si el vecino es un **Móvil** o una **Estación Base (Servidor Comunitario)** y si comparte internet.
* **Proxy local transparente (`127.0.0.1`):** El navegador interno enruta todo el tráfico HTTP/HTTPS (incluyendo cookies, redirecciones y formularios POST) por los túneles de la malla aunque el teléfono cliente tenga el Wi-Fi y los datos móviles apagados.
* **Modo Turbo Automático (Wi-Fi Direct):** Si ambos teléfonos tienen el chip Wi-Fi encendido (sin necesidad de estar conectados a un router), Pulse anuncia y negocia automáticamente un enlace directo Wi-Fi de alta velocidad.

### B. Unión de varios teléfonos tipo "RAID" + Mula de Datos (DTN)
* **Más rápido entre varios (RAID 0):** Cuando estás cerca de dos o más teléfonos Pulse con internet, Pulse divide descargas grandes en bloques y los pide en paralelo por cada vecino disponible.
* **Tolerancia a fallos:** Si un vecino se aleja a mitad de una descarga, Pulse reasigna automáticamente los bloques pendientes a los otros nodos conectados.
* **Mula de Datos (DTN):** Si no hay ningún nodo con internet cerca en ese instante, Pulse encola tu petición cifrada para sincronizarla cuando detecte un nodo con salida.

### C. Navegador Blindado con Escudo de 3 Capas + AdGuard DNS
Dentro del menú lateral encontrarás **Pulse Red / Navegador**, equipado con barra de direcciones, botones **Atrás / Adelante / Recargar** y protección anti-anuncios en **3 capas 100 % open-source**:
1. **Capa 1 — AdGuard DNS por defecto:** Resuelve dominios mediante **AdGuard DNS-over-HTTPS (`https://dns.adguard-dns.com/dns-query`)** con respaldo automático a los servidores DNS estándar de AdGuard (`94.140.14.14`, `94.140.15.15` e IPv6 `2a10:50c0::ad1:ff` / `2a10:50c0::ad2:ff`). Cuando AdGuard bloquea un dominio (`0.0.0.0`, `::` o `NXDOMAIN`), Pulse corta la conexión al instante y suma el bloqueo al contador **`Bloqueados`**. Puedes activarlo o desactivarlo desde el chip **AdGuard DNS** del navegador o en **Configuración > Seguridad**.
2. **Capa 2 — Motor Local `PulseShieldEngine`:** Filtra más de **10,700 dominios raíz** de publicidad y rastreadores (listas compactas open-source de *AdGuard*, *Peter Lowe* y rastreadores móviles) y limpia parámetros espía (`utm_*`, `fbclid`, `gclid`, etc.) en menos de 50 ms.
3. **Capa 3 — Filtrado Cosmético (CSS + `MutationObserver`):** Colapsa y oculta contenedores vacíos de anuncios (`adsbygoogle`, `doubleclick`, `taboola`, `outbrain`, banners flotantes) para que la lectura quede limpia.

* **Modo Pantalla Completa:** Pulsa el botón **`⛶`** en la barra de navegación (o maximiza un video HTML5) para ocultar la barra superior, el monitor de malla, los chips y las barras del sistema y ver la página al **100 %**. Un **botón flotante pequeño, semitransparente y arrastrable (`✕`)** en la esquina permite salir de pantalla completa con un toque.

**Modos de navegación:**
* **Escudo Estándar:** Bloquea anuncios y rastreadores en las 3 capas manteniendo el diseño completo del sitio.
* **Ahorro Malla:** Bloquea además videos pesados automáticos y reemplaza las imágenes por recuadros ligeros; **puedes tocar cualquier recuadro para cargar únicamente esa imagen**.
* **Lectura Pura (Brotli/Zstd):** Extrae solo el texto limpio del artículo con diseño oscuro de alto contraste y mínimo consumo de datos.

### D. Motor de Video Inteligente (Sin servidores externos)
* **YouTube adaptativo:** Prioriza **AV1** (hasta 720p, o 480p en un único enlace Bluetooth), luego **VP9**, y limita **H.264/AVC** a calidad SD (360p/480p), combinándolo con audio **Opus**.
* **TV en vivo (`.m3u8`):** Selecciona automáticamente la variante HLS SD de menor consumo.
* **Redes Sociales (Facebook, Instagram, X, TikTok):** Detiene la reproducción automática de videos en el muro hasta que el usuario pulse *Play*.

### E. Modo Servidor Comunitario ("Estación Base")
* **Prioridad en el RAID (80 %):** Al activarlo, anuncia su rol de Estación Base por BLE y Wi-Fi Direct en segundo plano (con servicio persistente `connectedDevice`) y asume la mayor carga de tráfico de los vecinos.
* **Almacén Caché Local (1 GB a 10 GB) + Firewall LAN estricto:** Guarda contenido público frecuente en caché y bloquea cualquier intento de conexión hacia redes locales privadas (`192.168.x.x`, `10.x.x.x`, `172.16.x.x`, `127.0.0.1`, IPv6 local), mostrando estadísticas reales en vivo cada 2 segundos.

### F. Seguridad, Acceso Automático y Capturas de Pantalla (`FLAG_SECURE`)
En **Configuración > Seguridad** puedes configurar al instante:
* **Cómo entrar a Pulse:** Elige entre **Exigir contraseña siempre (seguridad forzosa)** (por defecto, la contraseña nunca se guarda) o **Acceso automático**, que cifra la contraseña en el **Android Keystore** respaldado por hardware del teléfono para entrar directamente al abrir Pulse (se borra automáticamente si vuelves al modo forzoso o pulsas *Cerrar sesión*).
* **Bloquear capturas y grabación de pantalla (`FLAG_SECURE`)** (desactivado por defecto, se aplica al instante).
* **Bloqueador AdGuard DNS (DoH)** (activado por defecto).

---

## 3. Cómo instalar y probar `Pulse v1.0.1` en 2 teléfonos

1. Descarga **`Pulse-v1.0.1.apk`** desde la **Release `v1.0.1`** de tu repositorio privado `YayanOG/Pulse` e instálalo en **ambos teléfonos** (se actualiza directamente sobre `v1.0.0` conservando tu cuenta y contactos).
2. En el **Teléfono A (con Internet)**, abre **Pulse**, entra a **Pulse Red / Navegador** y activa **Compartir Internet** (o entra a **Servidor Comunitario** y activa la **Estación Base**), aceptando los permisos de Bluetooth y Dispositivos cercanos.
3. En el **Teléfono B (sin Internet)**, apaga Wi-Fi y datos móviles dejando **Bluetooth encendido**, abre **Pulse Red / Navegador** y espera unos segundos: descubrirá automáticamente al Teléfono A **sin necesidad de emparejarlos manualmente** y podrás navegar usando el túnel de malla.
