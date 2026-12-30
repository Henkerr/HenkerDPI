plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// One version for every platform: config.py is where a release bumps it.
val appVersion: String = Regex("""(?m)^APP_VERSION = "([^"]+)"""")
    .find(rootDir.resolve("../config.py").readText())!!.groupValues[1]
val (major, minor, patch) = appVersion.split(".").map { it.toInt() }
// Raise for every APK handed out under the same version, 0 to 9.
val build = 5

android {
    namespace = "com.henkerr.henkerdpi.lite"
    compileSdk = 36

    defaultConfig {
        // Google Play gets its own id (-PappId=com.blakfy.henkerdpi); the APK keeps the original one.
        applicationId = providers.gradleProperty("appId").getOrElse("com.henkerr.henkerdpi.lite")
        minSdk = 26
        targetSdk = 36
        versionName = appVersion
        versionCode = (major * 10000 + minor * 100 + patch) * 10 + build
    }

    sourceSets["main"].assets.srcDir("../../mobile")          // the site groups, shared with the iPhone

    // An update installs only over a build signed with the same key, so releases
    // need one fixed key. Without these variables the build falls back to the
    // machine's debug key, which is fine for testing and for nothing else.
    val store = System.getenv("HENKERDPI_KEYSTORE")
    signingConfigs {
        if (store != null) create("release") {
            storeFile = file(store)
            storePassword = System.getenv("HENKERDPI_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("HENKERDPI_KEY_ALIAS")
            keyPassword = System.getenv("HENKERDPI_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName(if (store != null) "release" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies { testImplementation("junit:junit:4.13.2") }
