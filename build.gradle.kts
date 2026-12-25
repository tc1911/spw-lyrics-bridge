
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java-library")
    kotlin("jvm") version "2.4.20"
    kotlin("kapt") version "2.4.20"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
}

group = "dev.tc191.spw"
version = "1.2.0"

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
    PluginName = "歌词桥"
    PluginDescription = "把 Salt Player 的歌词、曲目信息和播放进度上报给本地 lyrics hub（由 hub 转发给 Noctalia / Kotonoha 等显示端）"
    PluginVersion = "1.2.0"
    PluginProvider = "tc191"
}
