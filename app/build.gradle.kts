plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "de.freal.toleo"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "de.freal.toleo"
        minSdk = 28
        // 36, not 37: Android 17 ignores screenOrientation on large screens (the Fold's inner display)
        // for apps targeting 37, with no opt-out. At 36 the manifest opt-out below still works, so the
        // book can be read upside down when unfolded too.
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            // R8 takes the APK from ~84 MB (unused icons, Readium, media3) to a sideloadable size.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Personal sideload build: sign with the debug key so `assembleRelease` installs directly.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // OkHttp probes android.util.Log when it sees the Android stubs; let those return defaults in JVM tests.
    testOptions.unitTests.isReturnDefaultValues = true

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES")
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.addAll(
            "org.readium.r2.shared.ExperimentalReadiumApi",
            "androidx.compose.material3.ExperimentalMaterial3Api",
        )
    }
}

// `./gradlew testDebugUnitTest -Pwikiquote.live` also runs the tests that call the real Wikiquote API.
tasks.withType<Test>().configureEach {
    systemProperty("wikiquote.live", providers.gradleProperty("wikiquote.live").isPresent.toString())
    providers.gradleProperty("popular.epubs").orNull?.let { systemProperty("popular.epubs", it) }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.fragment.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.webkit)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.work.runtime)
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.palette)

    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)
    implementation(libs.readium.navigator)
    implementation(libs.jsoup)

    coreLibraryDesugaring(libs.desugar)
    testImplementation(libs.junit)
}
