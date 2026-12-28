import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Runs on Android 8+, so only Java APIs available there (API 26) may be used.
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_11) }
}

dependencies {
    implementation("io.ktor:ktor-server-cio-jvm:3.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test-junit"))
}

tasks.test {
    // A small heap proves that large transfers are streamed, not buffered.
    maxHeapSize = "256m"
    // Android always uses UTF-8 file names; a computer without a language setting may not.
    environment("LC_ALL", "C.UTF-8")
}

// ./gradlew :server:devServer -Pport=8080 -Phome=/some/dir   (login: alice / secret)
tasks.register<JavaExec>("devServer") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("fileserver.DevServerKt")
    args(providers.gradleProperty("port").getOrElse("8080"), providers.gradleProperty("home").getOrElse("."))
}
