# Grabador de pantalla (Android)

App propia, sin publicidad ni pagos, para grabar la pantalla del celu o la tablet con:

- **Video** de la pantalla (MP4, H.264)
- **Audio interno** (lo que suena en el equipo) mediante `AudioPlaybackCapture`
- **Micrófono** opcional (tu voz). Si activás los dos, se mezclan.

Requiere **Android 10 (API 29) o superior**. Los videos se guardan en `Películas/GrabadorPantalla` (aparecen en la Galería).

## Cómo compilar

### Opción A: con GitHub (sin instalar nada)
1. Creá un repositorio nuevo en GitHub y subí **todo el contenido** de esta carpeta (incluida la carpeta oculta `.github`).
2. Entrá a la pestaña **Actions**. Se ejecuta solo el workflow *Compilar APK* (si no, tocá *Run workflow*).
3. Cuando termine (unos 3-5 min), abrí la ejecución y bajá el archivo **GrabadorPantalla-apk**. Adentro está `app-debug.apk`.

### Opción B: con Android Studio
1. Abrí la carpeta con **File → Open**.
2. Aceptá que descargue Gradle 8.7 y el SDK de Android 34 si te lo pide.
3. **Build → Build APK(s)**. El APK queda en `app/build/outputs/apk/debug/app-debug.apk`.

## Instalar
Pasá el `app-debug.apk` al celu/tablet y abrilo. Android te va a pedir permitir "instalar apps desconocidas" para el explorador de archivos o el navegador desde el que lo abras.

## Uso
1. Elegí qué audio querés (interno, micrófono o ambos).
2. Tocá **Iniciar grabación** y aceptá los permisos. En Android 14 o superior, elegí **"Toda la pantalla"** en el aviso del sistema.
3. Para parar: botón **Detener** en la notificación o dentro de la app.

## Notas
- Algunas apps bloquean la captura de audio interno (por ejemplo Spotify, Netflix y algunas apps de bancos). Es una restricción de esas apps, no de este grabador.
- La orientación del video es la que tenga la pantalla al iniciar. En la tablet, ponela horizontal antes de grabar si la querés así.
- Con micrófono y sin auriculares puede entrar eco del parlante.
