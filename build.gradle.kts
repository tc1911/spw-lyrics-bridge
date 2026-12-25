
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java-library")
    kotlin("jvm") version "2.4.20"
    kotlin("kapt") version "2.4.20"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev25"
}

group = "dev.tc191.spw"
version = "1.1.0"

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
    PluginDescription = "把 Salt Player 的歌词和进度推给 Noctalia 歌词组件、Kotonoha，并通过本地 HTTP 接口供 SPlayer Next 插件取用"
    PluginVersion = "1.1.0"
    PluginProvider = "tc191"
}
