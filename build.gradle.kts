// Versions are pinned here, exactly; nothing in this build uses a dynamic version.
// AGP 9 ships built-in Kotlin support, so no kotlin-android plugin is applied.
plugins {
    id("com.android.library") version "9.2.1" apply false
    id("com.android.application") version "9.2.1" apply false
}
