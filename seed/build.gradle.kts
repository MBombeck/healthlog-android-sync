plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.healthlog.seed"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.healthlog.seed"
        // From here on Health Connect is part of the system.
        minSdk = 34
        targetSdk = 36
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.health.connect)
    implementation(libs.coroutines.android)
}
