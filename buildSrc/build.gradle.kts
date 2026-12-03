import java.util.Properties

plugins {
    `kotlin-dsl`
    idea
}

// warning: do not move down, that breaks things
val gradleProperties by lazy {
    Properties().apply {
        load(rootDir.parentFile.resolve("gradle.properties").inputStream())
    }
}

repositories {
    mavenLocal()
    mavenCentral()
    gradlePluginPortal()
    maven("https://maven.fabricmc.net")
    maven("https://maven.taumc.org/releases")
    maven("https://maven.neoforged.net/releases")
    maven("https://maven.wagyourtail.xyz/releases")
    maven("https://maven.wagyourtail.xyz/snapshots")
}

idea.module.isDownloadSources = true

kotlin {
    jvmToolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }

    compilerOptions.freeCompilerArgs.add("-Xcontext-parameters")
}

dependencies {
    compileOnly("com.google.code.gson:gson:2.13.1")
    implementation("org.ow2.asm:asm-tree:${"asm_version"()}")
    implementation("org.ow2.asm:asm-commons:${"asm_version"()}")
    implementation("org.jetbrains:annotations")
    implementation("net.fabricmc:tiny-remapper:0.8.7")

    implementation("xyz.wagyourtail.unimined:frontend:${"unimined_version"()}")
    implementation("org.taumc.gradle:compression:${"taugradle_version"()}")

    implementation("xyz.wagyourtail.unimined.mapping:unimined-mapping-library-jvm:1.2.2")
}

operator fun String.invoke() = gradleProperties.getProperty(this) ?: error("No property \"$this\"")

fun DependencyHandler.plugin(id: String, version: String) =
    implementation("$id:$id.gradle.plugin:$version")
