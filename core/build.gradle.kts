import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Reine Logik ohne Android: AirPlay-Protokoll und Update-Ablauf.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

dependencies {
    implementation(libs.bouncycastle)
    implementation(libs.ddplist)
    compileOnly(libs.json)
}
