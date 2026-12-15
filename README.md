# MkMusic 🎵

Reproductor de música local para Android, hecho a la medida de Luis: completo como
Musicolet, con extras que a Musicolet le faltan, ligero para teléfonos de gama baja
(probado en diseño para un Samsung Galaxy A10) y **100% offline**: no pide permiso de
Internet, no tiene anuncios y tu música nunca sale de tu teléfono.

Código, nombre e icono originales. Paquete: `com.djdeozz.mkmusic` · minSdk 26 (Android 8+).

## Funciones

**Biblioteca**
- Pestañas: Canciones, Álbumes, Artistas, Carpetas y Listas, con carátulas.
- Buscador por título, artista o álbum.
- Ordenar por título, artista, fecha agregada u duración.
- Ocultar audios cortos y filtro de duración mínima (en Ajustes).

**Reproducción**
- Reproducción en segundo plano con notificación y controles en pantalla de bloqueo
  (Media3 / ExoPlayer), foco de audio y pausa al desconectar audífonos.
- Cola editable en el orden real que seguirá (con o sin aleatorio): saltar a una canción, quitar canciones, vaciar la cola.
- Botón **Mix aleatorio** en Canciones: mezcla toda tu música con un toque.
- **Varias colas con nombre**, cada una recuerda su canción y posición (como Musicolet).
- Aleatorio, repetir todo / repetir una, favoritos.
- Velocidad 0.5x–2x sin cambiar el tono.
- Repetir tramo **A-B**.
- Temporizador de sueño por minutos o al terminar la canción.
- Letra sincronizada desde archivo `.lrc` junto a la canción (o `.txt` simple),
  con la línea actual resaltada, y botón **Buscar letra en Google** que abre el
  navegador con la búsqueda lista (la app sigue sin permiso de Internet).
- Compartir canción y ver detalles (tamaño, ruta, veces reproducida…).

**Listas**
- Crear, renombrar y eliminar listas; añadir/quitar canciones.
- Listas inteligentes: ❤ Favoritos, 🔥 Más escuchadas, 🆕 Recientes, 🕘 Historial,
  💤 Olvidadas (30+ días sin escuchar) y 👯 Posibles duplicadas.
- Exportar cualquier lista/álbum/carpeta como `.m3u`.

**Sonido**
- Ecualizador profesional propio (DSP con filtros biquad): **5, 10, 15 o 30
  bandas** elegibles, ±12 dB por banda con respuesta inmediata y preamp
  automático anti-saturación. Preajustes clásicos: Plano, Acústica, Clásica,
  Dance, Electrónica, Jazz, Pop, Rock, Vocal, Bajos y Agudos.
- Refuerzo de bajos real y sonido envolvente, cada uno con intensidad 0–100%.
- **Ajuste separado por salida**: altavoz, audífonos con cable y Bluetooth.

**Datos y respaldo**
- Estadísticas locales: veces reproducida y última vez, por canción.
- Editar título/artista/álbum/género/año, también **en lote** por álbum o artista.
  ⚠️ Honesto: los cambios se guardan dentro de MkMusic (override local); **no se
  reescriben las etiquetas del archivo**. Renombrar el archivo sí se intenta vía
  MediaStore, pero Android puede no permitirlo según la carpeta.
- Exportar/importar respaldo JSON (listas, favoritos, colas, estadísticas).
- Widget de pantalla de inicio con título, artista y controles.
- Ajustes completos: tema claro/oscuro/sistema, **color de toda la interfaz**
  (8 paletas combinadas), segundos de adelantar/atrasar (5/10/15/30),
  velocidad por defecto, pausa al desconectar audífonos, próximas canciones
  en la notificación, bandas del EQ, mantener pantalla encendida, reanudar
  la última cola al abrir, filtros de duración.
- **Notificación completa** estilo Musicolet: portada, favorito, anterior,
  atrasar/adelantar los segundos configurados, pausa, siguiente, cerrar y
  las próximas 2 canciones de la cola real.

**Lo que NO trae (a propósito, para seguir offline)**
- Sin streaming ni descargas de música.
- Sin buscar letras ni carátulas en línea: las letras vienen de tus archivos `.lrc`.

## Cómo subirlo a GitHub y obtener el APK

1. Crea un repositorio nuevo en GitHub (por ejemplo `MkMusic`).
2. Sube **todo el contenido de esta carpeta** al repositorio (que queden en la raíz
   `settings.gradle`, `app/`, `.github/`, etc.).
3. Al subirlo (push), GitHub Actions compila solo: entra a la pestaña **Actions**
   del repo y espera a que termine **Build APK** (unos minutos).
4. Abre esa ejecución y descarga el artefacto **MkMusic-APK**; adentro viene
   `app-debug.apk`.
5. Pasa el APK a tu teléfono e instálalo (Android pedirá permitir instalar apps
   desde esa fuente la primera vez).
6. Al abrir MkMusic, acepta el permiso de música (y el de notificaciones en
   Android 13+) para que lea tu biblioteca y muestre los controles.

> Nota: el código ya se compiló y empaquetó como APK de prueba (Android 8+,
> minSdk 26) antes de entregar este ZIP, corrigiendo un error en la notificación
> de reproducción. GitHub Actions debería compilarlo igual; si marca algún error,
> copia el log del paso que falló y se corrige en una ronda rápida.

## Estructura del proyecto

```
MkMusic/
├── .github/workflows/build-apk.yml   ← compila el APK en cada push
├── settings.gradle / build.gradle    ← AGP 8.5.2, Kotlin 2.0.20
└── app/
    ├── build.gradle                  ← minSdk 26, targetSdk 34, Media3 1.4.1
    └── src/main/
        ├── AndroidManifest.xml       ← sin permiso de Internet
        ├── java/com/djdeozz/mkmusic/
        │   ├── MainActivity.kt       ← biblioteca, pestañas, listas, colas, respaldo
        │   ├── PlayerActivity.kt     ← reproductor, letra, A-B, velocidad, sueño
        │   ├── PlaybackService.kt    ← MediaSessionService + ExoPlayer
        │   ├── Library.kt            ← MediaStore, grupos, listas inteligentes, .lrc
        │   ├── Db.kt                 ← SQLite: listas, favoritos, stats, colas
        │   ├── EqManager.kt          ← ecualizador por salida de audio
        │   ├── Dialogs.kt            ← ecualizador, editar datos, detalles
        │   ├── Adapters.kt           ← listas y carga de carátulas con caché
        │   ├── MusicWidget.kt        ← widget de pantalla de inicio
        │   ├── SettingsActivity.kt   ← ajustes
        │   └── Models.kt
        └── res/                      ← layouts, iconos vectoriales, temas
```

## Tecnología

Kotlin con Views clásicas + RecyclerView (sin Compose, para que corra ligero en gama
baja), AndroidX Media3 1.4.1 (ExoPlayer + MediaSession), SQLite propio para datos
locales y Storage Access Framework para respaldos.
