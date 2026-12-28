import java.io.FileInputStream
import java.util.Properties
import kotlin.toString

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    id("com.google.gms.google-services")
    id("com.google.firebase.crashlytics")
}

tasks.register("printVersionName") {
    group = "custom"
    description = "Output version name for use in env vars"
    doLast {
        println(android.defaultConfig.versionName)
    }
}

// The CI run number is meaningful only for the workflow that publishes jarvis-N.
val sourceCommit = providers.environmentVariable("GITHUB_SHA").orNull
    ?.takeIf { it.matches(Regex("[0-9a-f]{40}")) }.orEmpty()
// Opt in only on an explicitly marked candidate push. Other builds stay inert.
val modelShadow = providers.environmentVariable("GITHUB_WORKFLOW_REF").orNull
    ?.substringBefore('@')?.endsWith("/.github/workflows/portal-voice-tests.yml") == true &&
    providers.environmentVariable("GITHUB_REF_NAME").orNull == "codex/portal-voice-android" &&
    providers.environmentVariable("GITHUB_EVENT_NAME").orNull == "push" &&
    sourceCommit.isNotEmpty() && providers.exec {
        commandLine("git", "log", "-1", "--format=%s", sourceCommit)
    }.standardOutput.asText.get().trim().endsWith(" [wake-shadow]")

// Scope the experiment to the marked private candidate build. No release opt-in.
val attendedWake = providers.environmentVariable("GITHUB_WORKFLOW_REF").orNull
    ?.substringBefore('@')?.endsWith("/.github/workflows/portal-voice-tests.yml") == true &&
    providers.environmentVariable("GITHUB_REF_NAME").orNull == "codex/portal-voice-android" &&
    providers.environmentVariable("GITHUB_EVENT_NAME").orNull == "push" &&
    sourceCommit.isNotEmpty() && providers.exec {
        commandLine("git", "log", "-1", "--format=%s", sourceCommit)
    }.standardOutput.asText.get().trim().endsWith(" [attended-wake]")

val arrayTrial = providers.environmentVariable("PORTAL_ARRAY_TRIAL").orNull == "1"
val releaseWorkflow = providers.environmentVariable("GITHUB_WORKFLOW_REF").orNull
    ?.substringBefore('@')?.endsWith("/.github/workflows/test-build.yml") == true
val jarvisRun = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull
    ?.takeIf { releaseWorkflow && sourceCommit.isNotEmpty() && it.matches(Regex("[1-9][0-9]{0,17}")) }
    ?.let { "jarvis-$it" }.orEmpty()

android {
    namespace = "com.msp1974.vacompanion"
    compileSdk = 36

    val versionPropsFile = file("../version.properties")
    var code = 0

    if (versionPropsFile.canRead()) {
        val versionProps = Properties()
        versionProps.load(FileInputStream(versionPropsFile))
        code = versionProps["VERSION_CODE"].toString().toInt() + 1
        versionProps["VERSION_CODE"] = code.toString()
        versionProps.store(versionPropsFile.writer(), null)
    } else {
        throw GradleException("Could not read version.properties!")
    }

    defaultConfig {
        applicationId = "com.msp1974.vacompanion"
        minSdk = 26
        targetSdk = 36
        versionName = "0.14.1"
        versionCode = code
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SOURCE_COMMIT", "\"$sourceCommit\"")
        buildConfigField("String", "JARVIS_RUN", "\"$jarvisRun\"")
        buildConfigField("boolean", "MODEL_SHADOW", modelShadow.toString())
        buildConfigField("boolean", "ATTENDED_WAKE", attendedWake.toString())
        buildConfigField("boolean", "ARRAY_TRIAL", arrayTrial.toString())
        buildConfigField("long", "BUILD_TIME", "${System.currentTimeMillis()}L")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        // Throwaway key for test builds only, kept in the repo so every CI run signs the same way
        // and a new test build can update the one already installed.
        create("testDebug") {
            storeFile = file("test-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            storeFile = file(System.getenv("KEYSTORE_FILE") ?: "release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // Test builds install next to the released app instead of replacing it.
            applicationIdSuffix = ".mictest"
            versionNameSuffix = "-jarvis"
            signingConfig = signingConfigs.getByName("testDebug")
            // The test build listens on its own port and sends the wake word audio by default,
            // so it can run on a device next to the released app.
            buildConfigField("boolean", "TEST_BUILD", "true")
            ndk {
                abiFilters.add("arm64-v8a")
                abiFilters.add("armeabi-v7a")
            }
        }
        release {
            buildConfigField("boolean", "TEST_BUILD", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
            ndk {
                abiFilters.add("arm64-v8a")
                abiFilters.add("armeabi-v7a")
                debugSymbolLevel = "FULL"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val name = "vaca-${variant.outputs.first().versionName.get()}-${variant.name}.apk"
            (output as? com.android.build.api.variant.impl.VariantOutputImpl)?.outputFileName?.set(name)
        }
    }
}


dependencies {

    implementation(project(":microfeatures"))
    implementation(project(":webrtc-apm"))
    implementation(project(":sendspin"))
    implementation(project(":localvqe"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.core.splashscreen)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.analytics)
    implementation(libs.firebase.crashlytics.ndk)
    implementation(libs.play.services.base)
    implementation (libs.androidx.material.icons.extended)
    implementation (libs.androidx.preference.ktx)
    implementation (libs.timber)
    implementation (libs.onnxruntime.android)
    implementation (libs.semver)
    implementation (libs.androidx.webkit)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.compose)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.litert) {
        // ai-delivery is LiteRT's optional Play Feature Delivery path for downloading models
        // over-the-air - unused here since wake-word models ship in assets/. It drags in
        // asset-delivery -> work-runtime -> Room 2.5.0, whose generated WorkDatabase R8 can't
        // reconstruct, crashing every release build at process start before any app code runs.
        exclude(group = "com.google.android.play", module = "ai-delivery")
    }
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.ktor.network)
    implementation(libs.ktor.client.core) // Ktor-Core
    implementation(libs.ktor.client.okhttp) // Ktor-Engine
    implementation(libs.ktor.serialization.kotlinx.json) // Ktor- To work with Serialization
    implementation(libs.ktor.client.content.negotiation) // Serialization
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.mlkit.face.detection)
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
}
