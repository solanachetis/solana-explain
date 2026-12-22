import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.solanachetis.explain.demo"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.solanachetis.explain.demo"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = version.toString()
    }
    buildTypes {
        release {
            // Minified, to check that the library still works once R8 has been through it.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // FOR LOCAL TESTS ONLY: signed with the debug key of this computer, so that it can be installed.
            // A release with this signature must never be given to anyone or published.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // This one line brings the library, the wallet adapter and web3-solana. Declaring the wallet adapter here as well
    // would bring back the AndroidX test libraries that the library leaves out.
    implementation(project(":compose"))

    implementation(platform("androidx.compose:compose-bom:2026.06.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.2.21")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
