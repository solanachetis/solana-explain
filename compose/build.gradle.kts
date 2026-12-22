import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    `maven-publish`
}

description = "A Compose sheet that explains a Solana transaction before the wallet signs it."

android {
    namespace = "io.github.solanachetis.explain.compose"
    compileSdk = 36
    // Our strings are all called explain_…, so they never clash with those of the app.
    resourcePrefix = "explain_"

    defaultConfig {
        // What mobile-wallet-adapter-clientlib-ktx 2.1.1 asks for.
        minSdk = 24
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        // The layout tests draw the sheet with our resources.
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.maxHeapSize = "2g" }
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    explicitApi()
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":simulation"))
    // It asks for AndroidX test libraries at run time, which would add test activities and REORDER_TASKS to every app.
    api("com.solanamobile:mobile-wallet-adapter-clientlib-ktx:2.1.1") {
        exclude(group = "androidx.test")
        exclude(group = "androidx.test.ext")
    }

    implementation(platform("androidx.compose:compose-bom:2026.06.00"))
    api("androidx.compose.runtime:runtime")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")

    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.2.21")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation(platform("androidx.compose:compose-bom:2026.06.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // The empty activity the layout tests draw in. Tests only, so that it never reaches the manifest of an app.
    testImplementation("androidx.compose.ui:ui-test-manifest")
}

// The Android plugin creates the "release" component late.
afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
            }
        }
    }
}
