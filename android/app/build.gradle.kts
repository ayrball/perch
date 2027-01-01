plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val driveUiTest = project.hasProperty("driveUiTest")
require(!driveUiTest || !project.hasProperty("second")) {
    "Use either -PdriveUiTest or -Psecond, never both."
}

android {
    if (driveUiTest) {
        sourceSets.getByName("androidTest").java.srcDir("src/driveUiTest/java")
    }

    namespace = "com.perch.cam"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.perch.cam"
        minSdk = 26
        targetSdk = 35
        versionCode = 81
        versionName = "2.0.0-beta77"

        // -Pphones leaves out the libraries that only emulators need, for a much smaller file.
        ndk {
            abiFilters += if (project.hasProperty("phones")) listOf("arm64-v8a", "armeabi-v7a") else listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        // The Perch service (service/) that connects phones on different networks, for example
        // perchService=https://perch.example.workers.dev in ~/.gradle/gradle.properties.
        // Without it, the app works at home and in private networks only.
        buildConfigField("String", "PERCH_SERVICE", "\"${(findProperty("perchService") as String?).orEmpty()}\"")

        // These are public identifiers for an Auth0 Native application. Never embed a client secret.
        val issuer = providers.gradleProperty("auth0Issuer").orNull.orEmpty().trim()
        val audience = providers.gradleProperty("auth0Audience").orNull.orEmpty().trim()
        val clientId = providers.gradleProperty("auth0ClientId").orNull.orEmpty().trim()
        val service = providers.gradleProperty("perchService").orNull.orEmpty().trim().trimEnd('/')
        val accounts = issuer.isNotEmpty() && audience.isNotEmpty() && clientId.isNotEmpty() &&
            service.startsWith("https://")
        if (accounts) {
            require(issuer.matches(Regex("https://[a-z0-9.-]+/"))) { "Use https://your-auth0-domain/ for auth0Issuer" }
            require(clientId.matches(Regex("[A-Za-z0-9_-]+")) && audience != clientId) { "Check auth0ClientId and auth0Audience" }
            require(audience.all { it in '!'..'~' && it != '"' && it != '\\' }) { "Invalid auth0Audience" }
        }
        val domain = if (accounts) issuer.removePrefix("https://").removeSuffix("/") else ""
        manifestPlaceholders["auth0Domain"] = domain.ifEmpty { "disabled.invalid" }
        manifestPlaceholders["auth0Scheme"] = "https"
        manifestPlaceholders["perchAccounts"] = accounts.toString()
        buildConfigField("String", "AUTH0_DOMAIN", "\"$domain\"")
        buildConfigField("String", "AUTH0_AUDIENCE", "\"${if (accounts) audience else ""}\"")
        buildConfigField("String", "AUTH0_CLIENT_ID", "\"${if (accounts) clientId else ""}\"")

        for (field in listOf("FCM_APP_ID", "FCM_PROJECT_ID", "FCM_SENDER_ID", "FCM_API_KEY")) {
            val value = if (accounts) providers.gradleProperty(field).orNull.orEmpty().trim() else ""
            require(value.matches(Regex("[a-zA-Z0-9:_.-]*"))) { "Invalid Firebase client field" }
            buildConfigField("String", field, "\"$value\"")
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // -PdriveUiTest runs isolated UI tests with a plain Application.
        if (driveUiTest) {
            applicationIdSuffix = ".driveuitest"
            testInstrumentationRunner = "com.perch.cam.ui.DriveUiTestRunner"
            testInstrumentationRunnerArguments["class"] =
                "com.perch.cam.ui.DriveActionsInstrumentedTest,com.perch.cam.ui.AlertRecoveryInstrumentedTest," +
                "com.perch.cam.ui.RemoteSettingsInstrumentedTest"
        }
        // -Psecond installs next to the normal app, to try camera and viewer on one phone.
        if (project.hasProperty("second")) applicationIdSuffix = ".second"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/license.txt"
            excludes += "META-INF/NOTICE"
            excludes += "META-INF/NOTICE.txt"
            excludes += "META-INF/notice.txt"
            excludes += "META-INF/ASL2.0"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
        }
    }
}

// The camera phone serves the web viewer itself, so the built page goes into the app:
// run `npm ci && npm run build` in web-viewer/ first.
val webViewer = rootProject.file("../web-viewer/dist")
val copyWebViewer by tasks.registering(Sync::class) {
    from(webViewer)
    into(layout.buildDirectory.dir("generated/webViewer/viewer"))
    doFirst {
        if (!webViewer.resolve("index.html").exists()) {
            logger.warn("web-viewer/dist is missing: this app will not serve the web viewer.")
        }
    }
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/webViewer"))
tasks.named("preBuild") { dependsOn(copyWebViewer) }

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // CameraX
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.video)
    implementation(libs.androidx.camera.view)

    // Finds people, pets and vehicles on the phone
    implementation(libs.mediapipe.tasks.vision)
    implementation("org.tensorflow:tensorflow-lite:2.17.0")
    implementation("com.google.firebase:firebase-messaging:24.1.2")

    // WorkManager (Background Cloud Backup)
    implementation(libs.androidx.work.runtime.ktx)

    // Google Play Auth & Drive API
    implementation(libs.play.services.auth)
    implementation(libs.google.api.client.android)
    implementation(libs.google.api.services.drive)

    // Pairing: draw the QR code, and scan it with Google's scanner (no camera permission needed)
    implementation(libs.zxing.core)
    implementation(libs.play.services.code.scanner)

    // WebRTC for Live Streaming
    implementation(libs.stream.webrtc)

    // Finding a camera on another network
    implementation(libs.okhttp)
    implementation("com.auth0.android:auth0:4.3.2")

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.androidx.compose.ui.tooling)

    // Unit Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    // On-device (instrumented) tests: real SQLite, native WebRTC, real files
    if (driveUiTest) {
        androidTestImplementation(platform(libs.androidx.compose.bom))
        androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    }
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
