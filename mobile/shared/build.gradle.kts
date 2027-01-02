import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    android {
        namespace = "com.tidemusic.shared"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        minSdk = 26
        androidResources { enable = true }
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    // Never shipped: runs the shared tests and renders screens without a phone.
    jvm { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
    listOf(iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            baseName = "TideShared"
            isStatic = true
            binaryOption("bundleId", "com.tidemusic.shared")
        }
    }
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }

    sourceSets {
        // Plain Java, so the tests try the same sockets that Android ships. A source set between the two would cost the iPhone's its own.
        androidMain { kotlin.srcDir("src/javaNet/kotlin") }
        jvmTest { kotlin.srcDir("src/javaNet/kotlin") }
        commonMain.dependencies {
            api(libs.compose.runtime)
            api(libs.compose.foundation)
            api(libs.compose.ui)
            api(libs.compose.material3)
            implementation(libs.compose.backhandler)
            implementation(libs.compose.resources)
            api(libs.coroutines.core)
            api(libs.serialization.json)
            api(libs.ktor.core)
            implementation(libs.coil.compose)
            implementation(libs.coil.ktor)
            api(libs.okio)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
            implementation(libs.ktor.mock)
            implementation(libs.okio.fake)
        }
        androidMain.dependencies {
            implementation(libs.ktor.okhttp)
            implementation(libs.coroutines.android)
            implementation(libs.activity.compose)
            implementation(libs.javascriptengine)
            api(libs.media3.exoplayer)
            api(libs.media3.session)
            implementation(libs.media3.datasource)
            implementation(libs.media3.database)
        }
        iosMain.dependencies { implementation(libs.ktor.darwin) }
        jvmMain.dependencies { implementation(libs.ktor.okhttp) }
        jvmTest.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.compose.uitest)
            implementation(libs.coroutines.swing)
        }
    }
}

compose.resources {
    packageOfResClass = "tide.resources"
    publicResClass = true
}

// -Prenders=no leaves the slow screen renders out, -Prenders=only runs nothing else; CI does the two side by side.
tasks.withType<Test>().configureEach {
    when (providers.gradleProperty("renders").orNull) {
        "no" -> filter.excludeTestsMatching("*.RenderTest")
        "only" -> filter.includeTestsMatching("*.RenderTest")
    }
}
