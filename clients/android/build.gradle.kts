// Freefall for Android. The brain is the same Python package as on Mac,
// Windows and Linux (src/freefall), run on the phone by Chaquopy; the app is
// the client (capture, accessibility, touch, voice, overlay).
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.3.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
    id("com.chaquo.python") version "17.2.0" apply false
    // Screenshots of the Compose screens on the JVM (no device): -Pfreefall.screenshots=true
    id("app.cash.paparazzi") version "2.0.0-alpha04" apply false
}
