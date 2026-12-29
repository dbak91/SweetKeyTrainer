plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uk.co.dbak91.dabboard"
    compileSdk = 36

    defaultConfig {
        applicationId = "uk.co.dbak91.dabboard"
        minSdk = 26
        targetSdk = 36
        versionCode = 12
        versionName = "1.3.6"
    }

    signingConfigs {
        val ksFile = rootProject.file("keystore/dabboard-release.p12")
        val passFile = rootProject.file("keystore/dabboard-release.pass")
        val pass = System.getenv("DABBOARD_KEYSTORE_PASS")?.takeIf { it.isNotEmpty() }
            ?: passFile.takeIf { it.exists() }?.readText()?.trim()
        if (ksFile.exists() && !pass.isNullOrEmpty()) {
            create("release") {
                storeFile = ksFile
                storeType = "PKCS12"
                storePassword = pass
                keyAlias = "dabboard-release"
                keyPassword = pass
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        // The app reads these from assets; the engine copy is only for JVM tests.
        resources.excludes += "nlp/**"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":engine"))
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}
