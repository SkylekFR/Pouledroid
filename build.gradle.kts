plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

group = "pouledroid"

repositories {
    mavenCentral()
}

val ktor = "3.5.2"
val mcp = "0.16.0"

dependencies {
    implementation("io.modelcontextprotocol:kotlin-sdk-server:$mcp")
    implementation("io.modelcontextprotocol:kotlin-sdk-client:$mcp")
    implementation("io.ktor:ktor-server-cio:$ktor")
    implementation("io.ktor:ktor-client-cio:$ktor")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("com.github.ajalt.clikt:clikt:5.2.1")
    implementation("org.snakeyaml:snakeyaml-engine:3.2")
    implementation("org.tomlj:tomlj:2.2.0")
    implementation("org.slf4j:slf4j-simple:2.0.17")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

// Runs on Java 21 or newer, and builds with any JDK from 21 on.
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) }
}

application {
    applicationName = "pouledroid"
    mainClass.set("pouledroid.cli.MainKt")
    // A small heap is plenty: the server only coordinates emulators and waits on adb.
    // --enable-native-access: Clikt's terminal library (Mordant, through JNA or the FFM API) calls native
    // code to detect the terminal, and Java 24+ prints four "restricted method" warnings on every command
    // without it. The flag exists since Java 17, so Java 21 accepts it too. No library we ship uses
    // sun.misc.Unsafe, so --sun-misc-unsafe-memory-access (Java 23+ only) is not needed.
    applicationDefaultJvmArgs = listOf(
        "-Xmx256m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Djava.awt.headless=true",
        "--enable-native-access=ALL-UNNAMED",
    )
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// The release zip is always named pouledroid.zip, so installers can fetch "the latest one".
tasks.distZip { archiveFileName.set("pouledroid.zip") }
tasks.distTar { enabled = false }

// Bake the version into the jar so `pouledroid --version` can print it.
tasks.processResources {
    val v = project.version.toString()
    inputs.property("version", v)
    filesMatching("pouledroid/version.txt") { expand("version" to v) }
}
