import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.tidemusic.mobile"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "com.tidemusic.mobile"
        minSdk = 26
        targetSdk = 36
        versionName = "0.1.0"
        // Android refuses an update whose number isn't higher, so it follows from the name: 1.2.3 is 10203.
        versionCode = versionName!!.split('.').fold(0) { sum, part -> sum * 100 + part.toInt() }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The maintainer's key lives outside the repository. Without it, release builds are unsigned.
    val signing = file("${System.getProperty("user.home")}/.tide/android-signing.properties")
    if (signing.exists()) signingConfigs.create("maintainer") {
        val keys = Properties().apply { signing.inputStream().use(::load) }
        storeFile = file(keys.getProperty("storeFile"))
        storePassword = keys.getProperty("password")
        keyAlias = "tide"
        keyPassword = keys.getProperty("password")
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("maintainer")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.activity.compose)
}
