plugins {
    id("com.android.application")
}

android {
    namespace = "cz.marek.casovaosa"
    compileSdk = 35

    defaultConfig {
        applicationId = "cz.marek.casovaosa"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.0"
    }

    // Vlastní klíč z tajných proměnných GitHubu, jinak ladicí klíč stroje, který sestavuje (viz README).
    val ks = System.getenv("KEYSTORE_FILE").orEmpty()
    signingConfigs {
        if (ks.isNotEmpty()) create("vlastni") {
            storeFile = file(ks)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (ks.isNotEmpty()) "vlastni" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}
