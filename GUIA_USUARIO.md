# Guía de Usuario de Pulse (`org.pulse.mesh`)

¡Bienvenido a **Pulse**! Esta guía explica de forma simple y sin tecnicismos cómo funciona la aplicación, qué herramientas nuevas incluye y cómo probarla entre dos teléfonos paso a paso.

---

## 1. ¿Qué es Pulse y cómo funciona?

**Pulse** es una aplicación gratuita de código abierto (licencia **GNU GPLv3**) construida sobre la base segura de **Briar Project**.

En palabras sencillas, Pulse permite que varios teléfonos cercanos se ayuden entre sí para **chatear sin internet** y, cuando al menos uno de ellos tiene conexión (Wi-Fi o datos móviles), **compartir ese internet de forma segura y privada con los demás** usando únicamente **Bluetooth** o una conexión directa **Wi-Fi Direct**.

* **100 % compatible con Briar original:** Si tus amigos usan el Briar clásico, puedes agregarlos y chatear con ellos en mensajes privados, grupos, foros y blogs exactamente igual que siempre.
* **Sin servidores centrales ni espías:** No hay ningún servidor intermedio en la nube. Todo viaja cifrado de extremo a extremo entre los teléfonos y las páginas reales de internet. El teléfono que presta su internet actúa como un túnel ciego: **no puede ver qué páginas visitas ni leer tus datos HTTPS**.

---

## 2. Funciones nuevas añadidas en Pulse

### A. Internet compartido por Bluetooth puro y Wi-Fi Direct ("Modo Turbo")
* **Bluetooth puro:** Si tu teléfono tiene el Wi-Fi y los datos móviles completamente apagados, pero tiene el Bluetooth encendido, puede recibir internet desde otro teléfono Pulse cercano que sí tenga conexión.
* **Modo Turbo Automático (Wi-Fi Direct):** Si ambos teléfonos tienen el chip Wi-Fi encendido (sin necesidad de estar conectados a un router ni saber ninguna contraseña), Pulse usa el Bluetooth para encontrarse y abre automáticamente un túnel directo Wi-Fi de alta velocidad entre los dos.

### B. Unión de varios teléfonos tipo "RAID" + Mula de Datos (DTN)
* **Más rápido entre varios (RAID 0):** Cuando estás cerca de dos o más teléfonos Pulse con internet, Pulse divide cada página o video en pequeños bloques y descarga partes por cada vecino al mismo tiempo, sumando sus velocidades.
* **Sin cortes si alguien se va (Tolerancia a fallos):** Si un vecino apaga el Bluetooth o se aleja a mitad de una descarga, Pulse reasigna automáticamente los bloques que faltaban a los otros teléfonos conectados sin cortar el video ni la carga.
* **Mula de Datos (Sin ruta en tiempo real):** Si no hay ningún teléfono con internet cerca en ese momento, Pulse cifra tu petición y la guarda en una cola local. Cuando te cruces físicamente con otro nodo Pulse, se sincronizan en silencio y te traen la respuesta de vuelta cuando haya conexión.

### C. Navegador Blindado (Estilo Brave)
Dentro del menú lateral encontrarás **Pulse Red / Navegador**, un navegador diseñado para gastar el mínimo de megas y batería sobre la malla:
* **Escudo Anti-Anuncios y Rastreadores:** Bloquea publicidad, rastreadores y códigos de seguimiento (`utm_*`, `fbclid`, etc.) antes de pedirlos por Bluetooth. Muestra un contador en vivo con la cantidad de elementos bloqueados.
* **3 Modos de Ahorro:**
  1. **Escudo Estándar:** Bloquea anuncios y rastreadores manteniendo el diseño normal de las páginas.
  2. **Ahorro Malla:** Además de bloquear anuncios, evita descargar imágenes automáticamente y muestra recuadros ligeros para no gastar ancho de banda.
  3. **Lectura Pura (Brotli/Zstd):** Descarga únicamente el texto limpio del artículo altamente comprimido, ideal cuando la señal es muy débil.
* **Monitor de Red en Vivo:** En la parte superior ves cuántos teléfonos normales y cuántos Servidores Comunitarios están conectados, si estás usando Bluetooth o Wi-Fi Direct Turbo, la velocidad combinada del RAID y un interruptor rápido para compartir tu propio internet.

### D. Motor de Video Inteligente (Sin servidores externos)
Pulse optimiza automáticamente los videos para que funcionen fluido sobre Bluetooth/Wi-Fi Direct:
* **YouTube adaptativo:** Prioriza formatos modernos que consumen muchísimos menos datos: primero **AV1** (hasta 720p, o 480p si solo hay 1 nodo Bluetooth), luego **VP9**, y si solo existe el formato antiguo **H.264/AVC**, bloquea el HD y lo limita a calidad SD (360p/480p), siempre con audio eficiente **Opus**.
* **TV en vivo (`.m3u8`):** Detecta transmisiones en vivo en el navegador y elige automáticamente la pista SD de menor consumo.
* **Redes Sociales (Facebook, Instagram, X):** Impide que los videos del muro se descarguen y reproduzcan solos; solo descargan datos cuando tú pulsas *Play*.

### E. Modo Servidor Comunitario ("Estación Base")
Pensado para voluntarios que tienen buena conexión (fibra, satélite o datos ilimitados) y corriente eléctrica:
* **Prioridad en el RAID (75 %-85 %):** Al activarlo con un toque, los teléfonos vecinos le envían entre el 75 % y 85 % del tráfico pesado para cuidar la batería y los datos de los teléfonos normales.
* **Almacén Local (1 GB a 10 GB):** Guarda temporalmente archivos y fragmentos públicos populares para entregarlos rápido a varios vecinos sin volver a descargarlos de internet.
* **Protección total para el voluntario:** Permite limitar la velocidad máxima compartida (Mbps), el tope diario de datos (GB), el nivel mínimo de batería para auto-apagarse y bloquea estrictamente cualquier acceso a tu red doméstica o router (`192.168.x.x`, `10.x.x.x`, `172.16.x.x`, `127.0.0.1`).

### F. Interruptor de Capturas de Pantalla (`FLAG_SECURE`)
A diferencia de Briar original (que bloquea las capturas de pantalla a la fuerza), en Pulse puedes ir a **Configuración > Seguridad** y activar o desactivar **"Bloquear capturas y grabación de pantalla"** en cualquier momento. Viene **desactivado por defecto** y el cambio se aplica al instante sin reiniciar la app.

---

## 3. Cómo descargar, instalar y probar Pulse en 2 teléfonos

### Paso 1: Descargar e instalar `Pulse-v1.0.apk`
1. Entra desde tu navegador al enlace de la **Release `v1.0.0`** en tu repositorio privado de GitHub (iniciando sesión en tu cuenta) y descarga el archivo **`Pulse-v1.0.apk`**.
2. Pasa el archivo al segundo teléfono (por cable USB, tarjeta SD o compartir cercano) y ábrelo para instalarlo en ambos equipos (si Android pregunta, permite *"Instalar aplicaciones desconocidas"*).
3. Abre **Pulse** en ambos teléfonos, elige un nombre de usuario y una contraseña, y acepta los permisos de **Dispositivos cercanos (Bluetooth / Wi-Fi)** cuando aparezcan.

### Paso 2: Preparar la prueba real de 2 teléfonos
* **Teléfono A (el que comparte internet):**
  1. Mantén su conexión a **Internet encendida** (Wi-Fi o datos móviles) y su **Bluetooth encendido**.
  2. Empareja por Bluetooth el Teléfono A con el Teléfono B en los ajustes de Android (una sola vez).
  3. Abre **Pulse** en el Teléfono A, entra en el menú lateral (`☰`) -> **Pulse Red / Navegador** y activa el interruptor **Compartir Internet** (o activa **Servidor Comunitario** si quieres que actúe como Estación Base).
* **Teléfono B (el teléfono sin internet):**
  1. **Apaga completamente el Wi-Fi y los Datos Móviles** (o ponlo en Modo Avión y enciende **solo el Bluetooth**).
  2. Abre **Pulse** en el Teléfono B y entra en **Pulse Red / Navegador**.
  3. En pocos segundos, el monitor superior detectará al Teléfono A conectado por **Bluetooth RAID**.
  4. Escribe cualquier dirección web (por ejemplo `https://es.wikipedia.org` o `https://example.org`) y pulsa **Ir**: ¡verás cargar la página en el Teléfono B usando el internet del Teléfono A a través de Bluetooth puro!
  5. Si luego enciendes el chip Wi-Fi en ambos teléfonos (sin conectarse a ningún router), Pulse subirá automáticamente al **Modo Turbo Wi-Fi Direct** para darte mayor velocidad.
