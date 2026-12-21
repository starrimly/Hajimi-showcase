plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.starrim.andriodhajimi"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.starrim.andriodhajimi"
        minSdk = 28
        targetSdk = 35
        versionCode = 9
        versionName = "0.1.1"
    }

    val signingInputs = listOf("HAJIMI_STORE_FILE", "HAJIMI_STORE_PASSWORD", "HAJIMI_KEY_ALIAS", "HAJIMI_KEY_PASSWORD")
        .map { providers.environmentVariable(it).orNull }
    if (signingInputs.all { !it.isNullOrBlank() }) {
        signingConfigs.create("production") {
            storeFile = file(requireNotNull(signingInputs[0]))
            storePassword = signingInputs[1]
            keyAlias = signingInputs[2]
            keyPassword = signingInputs[3]
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Local builds without production credentials are deliberately unsigned.
            signingConfig = signingConfigs.findByName("production")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":core-state"))
    implementation(project(":core-ui"))
    implementation(project(":feature-pc-link"))
    implementation(project(":feature-quota"))
    implementation(project(":feature-rumi"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}
