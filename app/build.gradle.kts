import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing. Values come from the environment, or from local.properties (never committed):
//   KIDLOCK_KEYSTORE / kidlock.keystore                    path to the .jks file
//   KIDLOCK_KEYSTORE_PASSWORD / kidlock.keystore.password  store and key password
//   KIDLOCK_KEY_ALIAS / kidlock.key.alias                  key alias (defaults to "kidlock")
// Without them, release builds come out unsigned and debug builds are unaffected.
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun signingValue(env: String, prop: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() } ?: localProps.getProperty(prop)?.takeIf { it.isNotBlank() }

val releaseKeystore = signingValue("KIDLOCK_KEYSTORE", "kidlock.keystore")
val releasePassword = signingValue("KIDLOCK_KEYSTORE_PASSWORD", "kidlock.keystore.password")
val releaseAlias = signingValue("KIDLOCK_KEY_ALIAS", "kidlock.key.alias") ?: "kidlock"
if ((releaseKeystore == null) != (releasePassword == null)) {
    logger.warn("KidLock: only one of the keystore path and password is set, so the release build will be unsigned.")
}

android {
    namespace = "com.quasslabs.kidlock"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.quasslabs.kidlock"
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "1.0.0-beta.11"
    }

    sourceSets["main"].assets.srcDir("face-models/models")

    signingConfigs {
        if (releaseKeystore != null && releasePassword != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = releasePassword
                keyAlias = releaseAlias
                keyPassword = releasePassword
            }
        }
    }

    buildTypes {
        debug {
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") } // x86_64 is for the emulator
        }
        release {
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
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

// The face check models are too big to keep in the repository. They are downloaded once, checked against
// these SHA-256 sums, and packed into the app. KidLock itself never downloads anything.
val faceModels = mapOf(
    "face_detection_yunet/face_detection_yunet_2023mar.onnx" to
        "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
    "face_recognition_sface/face_recognition_sface_2021dec.onnx" to
        "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79",
)
val fetchFaceModels by tasks.registering {
    val folder = file("face-models/models")
    outputs.dir(folder)
    doLast {
        folder.mkdirs()
        for ((path, sum) in faceModels) {
            val target = File(folder, path.substringAfterLast("/"))
            fun matches() = target.exists() && MessageDigest.getInstance("SHA-256").digest(target.readBytes())
                .joinToString("") { "%02x".format(it) } == sum
            if (matches()) continue
            URI("https://github.com/opencv/opencv_zoo/raw/main/models/$path").toURL().openStream().use { input ->
                target.outputStream().use { input.copyTo(it) }
            }
            if (!matches()) {
                target.delete()
                throw GradleException("${target.name} does not have the expected SHA-256")
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(fetchFaceModels) }

dependencies {
    implementation("org.opencv:opencv:4.10.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    testImplementation("junit:junit:4.13.2")
    // Android's own org.json is only a stub in unit tests.
    testImplementation("org.json:json:20240303")
}
