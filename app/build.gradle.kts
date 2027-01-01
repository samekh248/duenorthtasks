import com.android.build.api.variant.BuildConfigField
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.baselineprofile)
    alias(libs.plugins.roborazzi)
    alias(libs.plugins.aboutlibraries)
}

// Client IDs come from local.properties or CI secrets, never from git (constitution, Technical Constraints).
val localProperties =
    Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.exists()) file.inputStream().use(::load)
    }

// Trimmed: a stray space or newline pasted into local.properties or a CI secret ends up inside the
// client ID, and Google then rejects sign-in with "[28444] Developer console is not set up correctly".
fun secret(name: String): String = (
    localProperties.getProperty(name)
        ?: System.getenv(name.uppercase().replace('.', '_'))
        ?: ""
    ).trim()

android {
    namespace = "app.duenorth.tasks"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "app.duenorth.tasks"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // CI passes APP_VERSIONCODE so every Play upload gets a higher number (T068).
        versionCode = secret("app.versionCode").toIntOrNull() ?: 2
        versionName = "0.1.2"

        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${secret("google.webClientId")}\"")
        buildConfigField("String", "MSAL_CLIENT_ID", "\"${secret("msal.clientId")}\"")
        buildConfigField("String", "MSAL_SIGNATURE_HASH", "\"${secret("msal.signatureHash")}\"")
        // Todoist only signs in registered apps with their client secret (spec 013).
        buildConfigField("String", "TODOIST_CLIENT_ID", "\"${secret("todoist.clientId")}\"")
        buildConfigField("String", "TODOIST_CLIENT_SECRET", "\"${secret("todoist.clientSecret")}\"")
        val todoistRedirect = secret("todoist.redirectUri").ifEmpty { "duenorth-todoist://auth" }
        buildConfigField("String", "TODOIST_REDIRECT_URI", "\"$todoistRedirect\"")
        // The redirect activity declared by :provider:todoist listens on this scheme and host.
        manifestPlaceholders["todoistRedirectScheme"] = todoistRedirect.substringBefore("://")
        manifestPlaceholders["todoistRedirectHost"] = todoistRedirect.substringAfter("://").substringBefore('/')
        // Path of the MSAL sign-in redirect activity declared by :provider:microsoft.
        manifestPlaceholders["msalSignatureHash"] = secret("msal.signatureHash")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing (T068). With Play App Signing this is the upload key; the keystore and its
    // passwords come from local.properties or CI secrets. Without them, release builds fall back to
    // the debug key so local builds and benchmarks keep working.
    signingConfigs {
        // The shared debug key (CI: DEBUG_STOREFILE), so optimized APKs keep the registered hashes.
        if (secret("debug.storeFile").isNotEmpty()) {
            getByName("debug") {
                storeFile = file(secret("debug.storeFile"))
            }
        }
        if (secret("release.storeFile").isNotEmpty()) {
            create("release") {
                storeFile = file(secret("release.storeFile"))
                storePassword = secret("release.storePassword")
                keyAlias = secret("release.keyAlias")
                keyPassword = secret("release.keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric downloads android-all itself, outside Gradle: point it at Google's copy of
        // Maven Central, which does not rate-limit shared cloud IPs the way Central does.
        unitTests.all {
            it.systemProperty(
                "robolectric.dependency.repo.url",
                "https://maven-central.storage-download.googleapis.com/maven2"
            )
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = true
        baseline = file("lint-baseline.xml")
    }
}

// benchmarkRelease and nonMinifiedRelease (made by the baselineprofile plugin, for macrobenchmarks
// and Baseline Profile generation) also get the fake provider and the adb seed receiver in
// src/benchmarkRelease, so they can sync without a real account (T037, T044). They also offer the
// demo account like debug builds, so a benchmark build is a non-debuggable, profile-compiled app
// people can try on a phone.
val benchmarkBuildTypes = setOf("benchmarkRelease", "nonMinifiedRelease")
android.sourceSets.configureEach {
    if (name == "debug" || name in benchmarkBuildTypes) kotlin.srcDir("src/demo/kotlin")
    if (name == "nonMinifiedRelease") kotlin.srcDir("src/benchmarkRelease/kotlin")
}
configurations.matching { it.name in benchmarkBuildTypes.map { type -> "${type}Implementation" } }.configureEach {
    dependencies.add(project.dependencies.create(project(":provider:fake")))
}
androidComponents {
    onVariants { variant ->
        if (variant.buildType in benchmarkBuildTypes) {
            variant.sources.manifests.addStaticManifestFile("src/benchmarkRelease/AndroidManifest.xml")
            // Benchmark builds (the "optimized" APK people try) keep the debug key, whose hashes are
            // the ones registered with Google and Microsoft.
            variant.signingConfig.setConfig(android.signingConfigs.getByName("debug"))
        }
        // MSAL's redirect must carry the hash of the key that signs the installed app. For a Play
        // install that is Google's app signing key, not the upload key, so release builds can take
        // their own hash (msal.releaseSignatureHash); everything else uses msal.signatureHash.
        val releaseHash = secret("msal.releaseSignatureHash")
        if (variant.buildType == "release" && releaseHash.isNotEmpty()) {
            variant.manifestPlaceholders.put("msalSignatureHash", releaseHash)
            val field = BuildConfigField("String", "\"$releaseHash\"", null)
            variant.buildConfigFields?.put("MSAL_SIGNATURE_HASH", field)
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:design"))
    implementation(project(":core:data"))
    implementation(project(":core:sync"))
    implementation(project(":provider:api"))
    // Only :app may see the concrete providers, and only to bind them in DI (constitution Principle III).
    implementation(project(":provider:google"))
    implementation(project(":provider:microsoft"))
    implementation(project(":provider:todoist"))
    debugImplementation(project(":provider:fake"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.work.runtime)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigation.compose)
    implementation(libs.datastore.preferences)
    implementation(libs.serialization.json)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.profileinstaller)
    implementation(libs.metrics.performance)
    implementation(libs.lifecycle.process)
    implementation(libs.zxing.core)
    implementation(libs.code.scanner)

    debugImplementation(libs.compose.ui.tooling)

    baselineProfile(project(":benchmark"))

    testImplementation(libs.junit4)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.work.testing)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    debugImplementation(libs.compose.ui.test.manifest)
}
