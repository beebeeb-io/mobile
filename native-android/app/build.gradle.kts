import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
}

// Only on the computer that signs releases; the file and the key are never in this repository.
val signing = rootProject.file("keystore.properties").takeIf { it.exists() }
    ?.let { file -> Properties().apply { file.inputStream().use(::load) } }

// The server and the account page of the builds that are not the real app. A server of your own, never the real one. As it stands: the computer
// the emulator runs on. Core takes an account page on that computer only as localhost, so that one needs `adb reverse tcp:5176 tcp:5176`.
val testApi = providers.gradleProperty("beebeeb.test.api").getOrElse("http://10.0.2.2:3001")
val testAccount = providers.gradleProperty("beebeeb.test.account").getOrElse("http://localhost:5176")

android {
    namespace = "io.beebeeb.drive"
    compileSdk { version = release(37) { minorApiLevel = 1 } }   // Compose 1.13 asks for 37.1

    defaultConfig {
        applicationId = "io.beebeeb.app"
        minSdk = 28
        targetSdk = 36
        versionCode = 100
        versionName = "1.1.0"
        manifestPlaceholders["appLabel"] = "Beebeeb Drive"
        // The web app: the links in our emails.
        manifestPlaceholders["accountLinkHost"] = "app.beebeeb.io"
        // The way back from that page, `beebeeb-drive://signin`. The same text as the id in AccountGate.
        manifestPlaceholders["beebeebProduct"] = "drive"
        buildConfigField("String", "API_ORIGIN", "\"https://api.beebeeb.io\"")
        // Where signing in begins, in the browser. As long as the server does not offer that, the app asks for the email and password itself.
        buildConfigField("String", "ACCOUNT_ORIGIN", "\"https://account.beebeeb.io\"")
        // Google's push service (platform G7, P63): the four values of our Firebase project, given as gradle properties. Empty means
        // Drive has no push from our server: those rows stay away and nothing fails. No google-services.json, ever in this repository.
        buildConfigField("String", "FCM_APP_ID", "\"${providers.gradleProperty("beebeeb.fcm.appId").getOrElse("")}\"")
        buildConfigField("String", "FCM_API_KEY", "\"${providers.gradleProperty("beebeeb.fcm.apiKey").getOrElse("")}\"")
        buildConfigField("String", "FCM_PROJECT_ID", "\"${providers.gradleProperty("beebeeb.fcm.projectId").getOrElse("")}\"")
        buildConfigField("String", "FCM_SENDER_ID", "\"${providers.gradleProperty("beebeeb.fcm.senderId").getOrElse("")}\"")
        buildConfigField("String", "CORE_REV", "\"${rootProject.file("CORE_REV").readText().trim().take(12)}\"")
        // The three core is built for. JNA and AndroidX bring more, and Android would pick one of those without core in it.
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    signingConfigs {
        if (signing != null) {
            create("release") {
                storeFile = rootProject.file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        // The release, beside the real app on one phone. Gradle allows no build type whose name starts with "test".
        // Never our own key: apps with the same key hand each other the sign-in, and this one talks to another server.
        create("trial") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".test"
            versionNameSuffix = "-test"
            signingConfig = signingConfigs.getByName("debug")
            manifestPlaceholders["appLabel"] = "Drive test"
            // The links of the real account belong to the real app.
            manifestPlaceholders["accountLinkHost"] = "localhost"
            buildConfigField("String", "API_ORIGIN", "\"$testApi\"")
            buildConfigField("String", "ACCOUNT_ORIGIN", "\"$testAccount\"")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            manifestPlaceholders["appLabel"] = "Drive debug"
            manifestPlaceholders["accountLinkHost"] = "localhost"
            buildConfigField("String", "API_ORIGIN", "\"$testApi\"")
            buildConfigField("String", "ACCOUNT_ORIGIN", "\"$testAccount\"")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/LICENSE*", "META-INF/NOTICE*", "DebugProbesKt.bin")
    }

    lint {
        checkReleaseBuilds = true
        abortOnError = true
    }
}

dependencies {
    // The look, and everything around the account. `account` also brings core's functions (uniffi.beebeeb_uniffi) and coroutines.
    implementation(libs.kit)
    implementation(libs.account)
    // The Google Play plan store of android-kit (P50); Google's billing library stays inside it.
    implementation(libs.billing)
    // Waking through Google's push service (platform P35, P63), from android-kit; Google's libraries stay inside it (rule 8).
    implementation("io.beebeeb.android:push-google")

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.preview)
    debugImplementation(libs.compose.tooling)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.serialization.core)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.fragment)
    implementation(libs.core.ktx)
    implementation(libs.datastore.preferences)

    // The camera for scanning a paper document; no edge finding.
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.compose)

    // Drive's own parts.
    implementation(libs.okhttp)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.ui.compose)
    implementation(libs.work.runtime)
    implementation(libs.glance.appwidget)
    implementation(libs.exifinterface)
    implementation(libs.documentfile)
}
