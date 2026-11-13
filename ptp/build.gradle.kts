import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure JVM library: PTP / PTP-IP protocol, testable without Android.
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
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Desktop smoke test against a real camera: ./gradlew :ptp:smokeTest -Pcamera=192.168.1.1
tasks.register<JavaExec>("smokeTest") {
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.jaggedjax.nikonremote.ptp.SmokeTestKt")
    (findProperty("camera") as String?)?.let { args(it) }
}
