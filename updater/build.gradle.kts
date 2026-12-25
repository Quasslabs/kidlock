plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signed with the same key as KidLock (see app/build.gradle.kts): KidLock only takes updates from an app
// that has its own key.
val releaseKeystore: String? = System.getenv("KIDLOCK_KEYSTORE")?.takeIf { it.isNotBlank() }
val releasePassword: String? = System.getenv("KIDLOCK_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.quasslabs.kidlock.updates"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.quasslabs.kidlock.updates"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0-beta.1"
    }

    signingConfigs {
        if (releaseKeystore != null && releasePassword != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = releasePassword
                keyAlias = System.getenv("KIDLOCK_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "kidlock"
                keyPassword = releasePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // Android's own org.json is only a stub in unit tests.
    testImplementation("org.json:json:20240303")
}
