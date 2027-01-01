import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Values come from the environment or from local.properties, which is never committed. The signing values are
// KidLock's own (see app/build.gradle.kts).
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun setting(env: String, prop: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() } ?: localProps.getProperty(prop)?.takeIf { it.isNotBlank() }

val releaseKeystore = setting("KIDLOCK_KEYSTORE", "kidlock.keystore")
val releasePassword = setting("KIDLOCK_KEYSTORE_PASSWORD", "kidlock.keystore.password")

// The house server's address, filled in on the sign-in screen so nobody has to type it. Empty by default.
val houseServer = setting("KIDLOCK_PARENT_SERVER", "kidlock.parent.server").orEmpty()
require(houseServer.none { it == '"' || it == '\\' }) { "The house server address has a character it cannot have." }

android {
    namespace = "com.quasslabs.kidlock.parent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.quasslabs.kidlock.parent"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0-beta.1"
        buildConfigField("String", "HOUSE_SERVER", "\"$houseServer\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (releaseKeystore != null && releasePassword != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = releasePassword
                keyAlias = setting("KIDLOCK_KEY_ALIAS", "kidlock.key.alias") ?: "kidlock"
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
