import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Simulierter Mac: baut eine echte AirPlay-Sitzung zum Empfänger auf und sendet Bild und Ton.
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

application {
    mainClass.set("io.github.happyviet2003.betterairplay.simulator.MainKt")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.ddplist)
}
