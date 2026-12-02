plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// A private debug build opts in explicitly. Never accept an admin or legacy service key.
val familyProject = providers.gradleProperty("justInCaseFamilyProject").orNull.orEmpty()
val familyKey = providers.gradleProperty("justInCaseFamilyPublishableKey").orNull.orEmpty()
require(familyProject.isEmpty() == familyKey.isEmpty()) { "Set both family validation properties or neither." }
require(familyProject.isEmpty() || familyProject.matches(Regex("[a-z]{20}"))) { "Invalid family project reference." }
require(familyKey.isEmpty() || familyKey.matches(Regex("sb_publishable_[A-Za-z0-9_-]+"))) { "Use a publishable key only." }

android {
    namespace = "com.justtobesafe.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.justtobesafe.app"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-prototype"
        buildConfigField("String", "FAMILY_PROJECT", "\"\"")
        buildConfigField("String", "FAMILY_KEY", "\"\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            if (familyProject.isNotEmpty()) {
                applicationIdSuffix = ".familyvalidation"
                versionNameSuffix = "-family-validation"
                manifestPlaceholders["appLabel"] = "JustInCase Family Test"
            }
            buildConfigField("String", "FAMILY_PROJECT", "\"$familyProject\"")
            buildConfigField("String", "FAMILY_KEY", "\"$familyKey\"")
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.08.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // CameraX + bundled on-device ML Kit; no Play Services download required.
    val cameraxVersion = "1.5.2"
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
}
