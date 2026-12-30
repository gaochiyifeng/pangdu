import java.util.Properties
import java.util.Base64
import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Public release policy is deliberately separate from the ignored signing configuration.
val releasePolicy = Properties().apply {
    rootProject.file("tools/release-policy.properties").inputStream().use { load(it) }
}
val approvedCertificate = releasePolicy.getProperty("approvedSha256", "")
val legacyCertificate = releasePolicy.getProperty("legacyDebugSha256")
val highestPublished = releasePolicy.getProperty("highestPublishedCode", "").toIntOrNull()
val manifestKeyId = releasePolicy.getProperty("manifestKeyId", "")
val manifestPublicKey = releasePolicy.getProperty("manifestPublicKeyBase64", "")
val stableFeed = releasePolicy.getProperty("stableFeed")
val policyPortalUrl = releasePolicy.getProperty("portalBaseUrl", "")
val policyControlRelayUrl = releasePolicy.getProperty("controlRelayUrl", "")
require(stableFeed.matches(Regex("https://[a-z0-9.-]+/updates/stable/latest[.]json")))
require(manifestKeyId.matches(Regex("[A-Za-z0-9_-]{0,64}")))
require(manifestPublicKey.isEmpty() || (manifestPublicKey.matches(Regex("[A-Za-z0-9+/]{43}=")) && Base64.getDecoder().decode(manifestPublicKey).size == 32))
val requestedCode = providers.gradleProperty("pangdu.versionCode").orNull?.toInt()
val buildCode = requestedCode ?: 30 // local debug only; release requires an explicit number and verified ceiling
require(buildCode in 14..2_100_000_000) { "Invalid v0.014 versionCode" }
val useReleaseKey = providers.gradleProperty("pangdu.releaseSigning").getOrElse("false").toBoolean()
val openSourceMode = providers.gradleProperty("pangdu.openSource").getOrElse("false").toBoolean()
val dogOnlyMode = providers.gradleProperty("pangdu.dogOnly").getOrElse(openSourceMode.toString()).toBoolean()
val localQaEnabled = providers.gradleProperty("pangdu.localQa").getOrElse("false").toBoolean()
val releaseSmokeTests = providers.gradleProperty("pangdu.releaseTests").getOrElse("false").toBoolean()
val nativeViewer = providers.gradleProperty("pangdu.nativeViewer").getOrElse("false").toBoolean()
val viewerFiles = layout.buildDirectory.dir("generated/pangduViewer")
if (nativeViewer) {
    val targetAbi = if (useReleaseKey) providers.gradleProperty("pangdu.releaseAbi").getOrElse("arm64-v8a")
        else providers.gradleProperty("pangdu.debugAbi").orNull
    require(!releaseSmokeTests && !localQaEnabled && targetAbi == "arm64-v8a") {
        "The integrated 60FPS viewer requires ARM64 ABI (arm64-v8a) and cannot be combined with localQa or releaseSmokeTests."
    }
    require(viewerFiles.get().file("embedding.jar").asFile.isFile) {
        "Run pc/PangduStream-engine/pangdu/android-controller-v014/build_viewer.py first."
    }
}
require(!localQaEnabled || (!useReleaseKey && !releaseSmokeTests)) {
    "Local QA cannot be combined with release signing or release instrumentation."
}
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (useReleaseKey && approvedCertificate.isNotEmpty() && file.isFile) file.inputStream().use { input -> load(input) }
}
val signingConfigured = listOf("storeFile","storePassword","keyAlias","keyPassword").all { !keystoreProperties.getProperty(it).isNullOrBlank() }
val signingFile = if (signingConfigured) file(keystoreProperties.getProperty("storeFile")) else null
val verifyReleaseIdentity = tasks.register("verifyReleaseIdentity") {
    group = "verification"
    doLast {
        check(useReleaseKey) { "Release requires explicit -Ppangdu.releaseSigning=true. Use assembleDebug for development." }
        check(approvedCertificate.matches(Regex("[0-9a-f]{64}")) && approvedCertificate != legacyCertificate) {
            "Release signing certificate is unapproved or matches the legacy debug certificate."
        }
        check(manifestKeyId.isNotEmpty() && manifestPublicKey.isNotEmpty()) { "Independent update verification key not registered." }
        check(highestPublished != null && highestPublished!! >= 13 && requestedCode != null && buildCode > highestPublished!!) {
            "An explicitly allocated versionCode above the verified highest published code is required."
        }
        val store = signingFile
        check(signingConfigured && store != null && store.isFile) { "Release signing configuration is incomplete." }
        val password = keystoreProperties.getProperty("storePassword").toCharArray()
        val actual = try {
            val certificate = KeyStore.getInstance(store, password).getCertificate(keystoreProperties.getProperty("keyAlias"))
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            throw GradleException("Cannot verify public signing certificate. Check the release configuration.")
        } finally { password.fill(0.toChar()) }
        check(actual == approvedCertificate) { "Signing certificate does not match the approved SHA-256." }
    }
}

// The installed iQOO is ARM64. A separate x86_64 build runs the same optimized
// production code on the QA emulator; desktop/legacy ABIs are never bundled together.
val releaseAbi = providers.gradleProperty("pangdu.releaseAbi").getOrElse("arm64-v8a")
require(releaseAbi in setOf("arm64-v8a", "x86_64")) { "Unsupported release ABI: $releaseAbi" }

val releaseSmokeSources = tasks.register<Sync>("prepareReleaseSmokeSources") {
    from("src/androidTest/java") {
        include("cn/pocket/assistant/background/*.java")
        include("cn/pocket/assistant/device/EmulatorAccessibilitySetup.kt")
        include("cn/pocket/assistant/execution/MikaExecutionActivationInstrumentedTest.kt")
        include("cn/pocket/assistant/MikaWifiIndependentInstrumentedTest.kt")
    }
    into(layout.buildDirectory.dir("generated/releaseSmokeSources"))
}

android {
    namespace = "cn.pocket.assistant"
    compileSdk = 36
    defaultConfig {
        applicationId = "cn.pocket.assistant"
        minSdk = 31
        targetSdk = 35
        versionCode = buildCode
        versionName = "0.014"
        buildConfigField("boolean", "STARTUP_TIMING", "false")
        buildConfigField("boolean", "NATIVE_VIEWER", nativeViewer.toString())
        buildConfigField("boolean", "OPEN_SOURCE_MODE", openSourceMode.toString())
        buildConfigField("boolean", "DOG_ONLY", dogOnlyMode.toString())
        val effectiveReleaseFeed = if (openSourceMode) providers.gradleProperty("pangdu.updateFeed").orElse("").get() else stableFeed
        val effectiveReleaseKeyId = if (openSourceMode) providers.gradleProperty("pangdu.updateKeyId").orElse("").get() else manifestKeyId
        val effectiveReleasePubKey = if (openSourceMode) providers.gradleProperty("pangdu.updatePublicKey").orElse("").get() else manifestPublicKey
        val effectivePortalUrl = if (openSourceMode) providers.gradleProperty("pangdu.portalUrl").orElse("").get()
            else providers.gradleProperty("pangdu.portalUrl").orElse(policyPortalUrl).get()
        val effectiveControlRelay = if (openSourceMode) providers.gradleProperty("pangdu.controlRelayUrl").orElse("").get()
            else providers.gradleProperty("pangdu.controlRelayUrl").orElse(policyControlRelayUrl).get()
        buildConfigField("String", "UPDATE_FEED", "\"$effectiveReleaseFeed\"")
        buildConfigField("String", "UPDATE_KEY_ID", "\"$effectiveReleaseKeyId\"")
        buildConfigField("String", "UPDATE_PUBLIC_KEY", "\"$effectiveReleasePubKey\"")
        buildConfigField("String", "DEFAULT_PORTAL_URL", "\"$effectivePortalUrl\"")
        buildConfigField("String", "DEFAULT_CONTROL_RELAY", "\"$effectiveControlRelay\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (releaseSmokeTests) testProguardFiles("test-proguard-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    signingConfigs {
        create("release") {
            if (signingConfigured) {
                storeFile = signingFile
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug {
            buildConfigField("boolean", "STARTUP_TIMING", "true")
            buildConfigField("boolean", "NATIVE_VIEWER", nativeViewer.toString())
            // Self-use in-app update channel (blank in OPEN_SOURCE_MODE so no personal server is baked in).
            val debugFeed = if (openSourceMode) providers.gradleProperty("pangdu.debugUpdateFeed").orElse("").get()
                else providers.gradleProperty("pangdu.debugUpdateFeed").orElse("").get()
            val debugKeyId = if (openSourceMode) providers.gradleProperty("pangdu.debugUpdateKeyId").orElse("").get()
                else providers.gradleProperty("pangdu.debugUpdateKeyId").orElse("pangdu-opensource").get()
            val debugPubKey = if (openSourceMode) providers.gradleProperty("pangdu.debugUpdatePublicKey").orElse("").get()
                else providers.gradleProperty("pangdu.debugUpdatePublicKey").orElse("").get()
            buildConfigField("String", "UPDATE_FEED", "\"$debugFeed\"")
            buildConfigField("String", "UPDATE_KEY_ID", "\"$debugKeyId\"")
            buildConfigField("String", "UPDATE_PUBLIC_KEY", "\"$debugPubKey\"")
            // Keep the usual universal emulator build; an opt-in build targets a single test device.
            providers.gradleProperty("pangdu.debugAbi").orNull?.let { abi ->
                require(abi in setOf("arm64-v8a", "x86_64")) { "Unsupported debug ABI: $abi" }
                ndk { abiFilters += abi }
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk { abiFilters += releaseAbi }
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "release-smoke-abi.pro")
        }
        // Silky R8-optimized beta build signed with the same dev/beta key so it upgrades Build 35/36 seamlessly.
        create("betaRelease") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            buildConfigField("boolean", "STARTUP_TIMING", "true")
            buildConfigField("boolean", "NATIVE_VIEWER", nativeViewer.toString())
            val betaFeed = if (openSourceMode) providers.gradleProperty("pangdu.debugUpdateFeed").orElse("").get()
                else providers.gradleProperty("pangdu.debugUpdateFeed").orElse("").get()
            val betaKeyId = if (openSourceMode) providers.gradleProperty("pangdu.debugUpdateKeyId").orElse("").get()
                else providers.gradleProperty("pangdu.debugUpdateKeyId").orElse("pangdu-opensource").get()
            val betaPubKey = if (openSourceMode) providers.gradleProperty("pangdu.debugUpdatePublicKey").orElse("").get()
                else providers.gradleProperty("pangdu.debugUpdatePublicKey").orElse("").get()
            buildConfigField("String", "UPDATE_FEED", "\"$betaFeed\"")
            buildConfigField("String", "UPDATE_KEY_ID", "\"$betaKeyId\"")
            buildConfigField("String", "UPDATE_PUBLIC_KEY", "\"$betaPubKey\"")
        }
        // Opt-in, non-debuggable performance build. Never sign it with the release key.
        if (localQaEnabled) {
            val production = getByName("release")
            create("localQa") {
                initWith(production)
                isDebuggable = false
                signingConfig = signingConfigs.getByName("debug")
                applicationIdSuffix = ".qa"
                matchingFallbacks += "release"
                buildConfigField("boolean", "STARTUP_TIMING", "true")
            }
        }
    }
    if (nativeViewer) {
        listOf("debug", "release").forEach { variantName ->
            sourceSets.getByName(variantName) {
                java.srcDir("src/nativeViewer/java")
                manifest.srcFile("src/nativeViewer/AndroidManifest.xml")
                jniLibs.srcDir(viewerFiles.map { it.dir("jniLibs") })
                assets.srcDir(viewerFiles.map { it.dir("assets") })
            }
        }
        sourceSets.getByName("androidTest").java.srcDir("src/nativeViewerTest/java")
        packaging.jniLibs.useLegacyPackaging = true
        packaging.dex.useLegacyPackaging = true
        packaging.jniLibs.keepDebugSymbols += setOf("**/MediaCodec", "**/libflutter.so", "**/libapp.so", "**/libc++_shared.so")
        androidResources.ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:vosk-model-small-cn-0.22.zip"
    } else if (providers.gradleProperty("pangdu.slimApk").getOrElse("false").toBoolean() || dogOnlyMode) {
        if (providers.gradleProperty("pangdu.slimApk").getOrElse("false").toBoolean()) {
            packaging.jniLibs.useLegacyPackaging = true
            packaging.dex.useLegacyPackaging = true
        }
        val baseIgnore = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~:vosk-model-small-cn-0.22.zip"
        androidResources.ignoreAssetsPattern = if (dogOnlyMode) "$baseIgnore:sister.json:sister:classic:petlive:pet3d" else baseIgnore
    }
    if (releaseSmokeTests) {
        testBuildType = "release"
        sourceSets.getByName("androidTest") {
            java.setSrcDirs(listOf("src/releaseAndroidTest/java", layout.buildDirectory.dir("generated/releaseSmokeSources")))
            manifest.srcFile("src/releaseAndroidTest/AndroidManifest.xml")
        }
    }
    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

// Gate both APK and bundle packaging, including direct task invocation. Debug remains independent.
tasks.matching { it.name in setOf("preReleaseBuild","validateSigningRelease","packageRelease","packageReleaseBundle","signReleaseBundle","assembleRelease","bundleRelease") }
    .configureEach { dependsOn(verifyReleaseIdentity) }

if (releaseSmokeTests) {
    tasks.matching { it.name == "preReleaseAndroidTestBuild" }.configureEach { dependsOn(releaseSmokeSources) }
}

dependencies {
    if (nativeViewer) {
        add("debugImplementation", files(viewerFiles.map { it.file("embedding.jar") }))
        add("releaseImplementation", files(viewerFiles.map { it.file("embedding.jar") }))
    }
    implementation(project(":mika-control-core"))
    implementation(project(":mika-control-android"))
    val composeBom = platform("androidx.compose:compose-bom:2025.02.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.github.topjohnwu.libsu:core:6.0.0")
    implementation("com.github.topjohnwu.libsu:service:6.0.0")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.github.mwiede:jsch:0.2.26")
    implementation("com.google.zxing:core:3.5.3")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.1")
    if (!releaseSmokeTests) {
        androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
        androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    }
}
