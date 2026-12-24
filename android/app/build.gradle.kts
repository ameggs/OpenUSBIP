plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.openusbip.server"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.openusbip.server"
        minSdk = 24          // Android 7.0; UsbManager host API is much older
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            // adb-driven autostart hook is allowed in debug and perf builds.
            buildConfigField("boolean", "AUTOSTART", "true")
        }
        release {
            isMinifyEnabled = false
            buildConfigField("boolean", "AUTOSTART", "false")
        }
        /**
         * Release-quality (non-debuggable, AOT-compiled, no per-URB logs)
         * build that keeps the adb autostart hook for measurement, signed
         * with the debug key so it installs over the debug build.
         */
        create("perf") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("boolean", "AUTOSTART", "true")
        }
    }

    buildFeatures {
        // Needed for the debug-only automation hook in MainActivity.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") { java.srcDirs("src/main/java", "src/main/kotlin") }
        getByName("test") { java.srcDirs("src/test/kotlin") }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Raw usbfs ioctls for the isochronous probe (Android exposes no API for them).
    implementation("net.java.dev.jna:jna:5.14.0@aar")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
