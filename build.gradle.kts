
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java-library")
    kotlin("jvm") version "2.4.20"
    kotlin("kapt") version "2.4.20"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
}

group = "dev.tc191.spw"
version = "1.0.0"

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly(libs.spw.workshop.api)
    kapt(libs.spw.workshop.api)
}

spmod {
    PluginClass = "dev.tc191.spw.lyricsbridge.MainPlugin"
    PluginId = "dev.tc191.spw.lyricsbridge"
    PluginName = "Noctalia 歌词桥"
    PluginDescription = "把 Salt Player 的歌词、进度和播放状态推送给 Noctalia 的歌词组件"
    PluginVersion = "1.0.0"
    PluginProvider = "tc191"
}
