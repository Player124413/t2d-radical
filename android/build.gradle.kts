// T2D Radical — Android port root build.
// AGP 8.5.x needs Gradle 8.7+ and JDK 17 (the CI workflow pins exactly that pair).
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
