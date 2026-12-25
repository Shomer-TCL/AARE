// AARE car launcher: Android Auto over USB only, apps shown on a hidden display that is streamed to
// the car. Built for the Shomer ROM (TCL Flip 2, Android 11, armeabi-v7a) and signed with the
// platform key as a privileged app; see rom/README.md.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "net.prototux.aare"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.shomer.aare"
        // The Shomer ROM is Android 11; the hidden display, injection and audio policy are used
        // as they work there.
        minSdk = 30
        targetSdk = 30
        // The emulator check of the car screen (src/androidTest), nothing of it is in the app.
        testInstrumentationRunner = "net.prototux.aare.CarCheck"
        versionCode = 3
        versionName = "0.1.2"
        ndk { abiFilters += "armeabi-v7a" }
    }

    signingConfigs {
        // The production (platform) key from the environment. Without it the release APK is
        // unsigned; sign it with the platform key in the ROM build.
        val keystore = providers.environmentVariable("AARE_KEYSTORE").orNull
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = providers.environmentVariable("AARE_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("AARE_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("AARE_KEY_PASSWORD").orNull
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            optimization {
                enable = true
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The simulated head unit of the protocol's tests, for the emulator check of a whole car session.
    sourceSets {
        getByName("androidTest").kotlin.directories.add("../aap/src/test/kotlin/net/prototux/aare/aap/sim")
    }
    buildFeatures {
        buildConfig = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**", "**/*.proto", "DebugProbesKt.bin")
    }
    lint {
        // a platform-signed ROM app
        disable += setOf("ProtectedPermissions", "QueryAllPackagesPermission", "ExpiredTargetSdkVersion", "OldTargetApi")
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation(project(":aap"))
    testImplementation(libs.junit)
}
