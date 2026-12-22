plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val repoName = System.getenv("GITHUB_REPOSITORY") ?: "IngoPodolak/HA-Shield-TV-Launcher"

android {
    namespace = "de.ingo.tvhome"
    compileSdk = 34

    defaultConfig {
        applicationId = "de.ingo.tvhome"
        minSdk = 26
        targetSdk = 33
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
        versionCode = runNumber
        versionName = "1.0.$runNumber"
        buildConfigField("String", "REPO", "\"$repoName\"")
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = "tvhome123"
            keyAlias = "tvhome"
            keyPassword = "tvhome123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    packaging {
        resources {
            excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.md", "META-INF/DEPENDENCIES", "META-INF/versions/**")
        }
    }
    androidResources {
        noCompress += listOf("jpg", "tflite")
    }
}

dependencies {
    // Personen- und Haustiererkennung im Bild der TV-Kamera
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("dev.mobile:dadb:1.2.7") {
        exclude(group = "org.junit.platform")
        exclude(group = "org.junit.jupiter")
        exclude(group = "junit")
        exclude(group = "org.opentest4j")
        exclude(group = "org.apiguardian")
    }
}
