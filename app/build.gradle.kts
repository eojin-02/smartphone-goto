plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.skygoto"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.skygoto"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        // 에뮬레이터/실기에서 로컬 서버: adb reverse tcp:8080 tcp:8080
        buildConfigField("String", "API_BASE", "\"http://127.0.0.1:8080\"")
    }

    // Keep regular debug builds portable when the local ARM64 solver is absent.
    if (file("src/debug/jniLibs/arm64-v8a/libastap_cli.so").isFile) {
        buildTypes.getByName("debug").ndk.abiFilters += "arm64-v8a"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin.compilerOptions.jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libastap_cli.so"
    }
    packaging.resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
}

dependencies {
    implementation("com.google.code.gson:gson:2.12.1")
    val compose = platform("androidx.compose:compose-bom:2025.10.00")
    implementation(compose)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-service:2.9.4")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("com.squareup.okhttp3:okhttp:5.2.1")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation(compose)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
