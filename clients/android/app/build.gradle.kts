plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

if (project.findProperty("freefall.screenshots")?.toString().toBoolean()) apply(plugin = "app.cash.paparazzi")

val screenshots = project.findProperty("freefall.screenshots")?.toString().toBoolean()
// Paparazzi 2.0.0-alpha04's report hook breaks Gradle's HTML test report; the XML results and PNGs are kept.
if (screenshots) tasks.withType<Test>().configureEach { reports.html.required.set(false) }

android {
    namespace = "dev.freefall.android"
    // Paparazzi screenshot tests only build with the plugin (-Pfreefall.screenshots=true).
    if (screenshots) sourceSets.getByName("test").java.srcDir("src/screenshots/java")
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.freefall.android"
        // API 30: AccessibilityService.takeScreenshot and ACTION_IME_ENTER.
        minSdk = 30
        targetSdk = 36
        versionCode = 306
        versionName = "0.3.6"
        ndk {
            // Phones (arm64) and the x86_64 emulator.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // R8 drops unused Compose and Kotlin code (the debug APK is ~4x larger).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key so `assembleRelease` gives an
            // installable APK; replace with your own key to publish.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}")
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // Material 3 Expressive (shapes, button groups, floating toolbar, loading indicator).
        optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }
}

chaquopy {
    defaultConfig {
        version = "3.13"
        // Chaquopy compiles the brain with a build Python of the same version.
        System.getenv("FREEFALL_BUILD_PYTHON")?.let { buildPython(it) }
        // Read by path (__file__): the brain's JSON files and certifi's CA bundle.
        extractPackages("freefall", "certifi")
        // -Pfreefall.jvmTestsOnly=true skips the Python packages (JVM unit
        // tests only; the APK it builds has no working brain).
        if (!(project.findProperty("freefall.jvmTestsOnly")?.toString().toBoolean())) pip {
            // The brain's runtime dependencies on the phone, pinned as in
            // pyproject.toml. Pillow comes from Chaquopy's Android wheels.
            install("httpx==0.29.0")
            install("httpcore==1.0.9")
            install("h11==0.16.0")
            install("anyio==4.16.0")
            install("idna==3.20")
            install("certifi==2026.11.20")
            install("typing-extensions==4.16.0")
            install("websockets==15.0.1")
            install("python-socks==3.2.2")
            install("pillow")
        }
    }
    sourceSets {
        getByName("main") {
            // The one brain: the repository's src/freefall, unchanged.
            srcDir("../../../src")
            srcDir("src/main/python")
        }
    }
}

dependencies {
    // Compose 1.11 (the newest that builds with AGP 8; 1.13 needs AGP 9.1).
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    // Material 3 Expressive (shape morphs, connected buttons, loading indicator):
    // the last 1.5 alpha for AGP 8, as Convx uses.
    implementation("androidx.compose.material3:material3:1.5.0-alpha18")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material:material-icons-extended")
    // Liquid glass (blur, lens refraction, highlights): Kyant's backdrop, Apache-2.0.
    implementation("io.github.kyant0:backdrop:1.0.6")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
