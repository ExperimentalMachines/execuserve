/*
 * Many conversations in one forward pass, through JNI: the engine's SharedSession over the C++
 * in android/executorch/src/main/cpp. Plain JVM, so the phone and a desktop run the same code.
 */
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(project(":shared:engine"))
}
