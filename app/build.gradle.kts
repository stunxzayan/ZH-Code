plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val zhVersionCodeRaw = providers.gradleProperty("zhVersionCode").orNull
val zhVersionCode = if (zhVersionCodeRaw == null) {
    2
} else {
    zhVersionCodeRaw.toIntOrNull()
        ?: error("zhVersionCode must be an integer, got '$zhVersionCodeRaw'")
}
val zhVersionName = providers.gradleProperty("zhVersionName").orNull?.also {
    require(it.isNotBlank()) { "zhVersionName must not be blank" }
} ?: "0.2.0"
require(zhVersionCode in 1..Int.MAX_VALUE) { "zhVersionCode must fit in a positive Android version code" }

val releaseStorePath = System.getenv("ZH_RELEASE_KEYSTORE")?.takeIf { it.isNotBlank() }
val releaseStorePassword = System.getenv("ZH_RELEASE_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val releaseKeyAlias = System.getenv("ZH_RELEASE_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val releaseKeyPassword = System.getenv("ZH_RELEASE_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
if (releaseStorePath != null) {
    val missing = buildList {
        if (releaseStorePassword == null) add("ZH_RELEASE_KEYSTORE_PASSWORD")
        if (releaseKeyAlias == null) add("ZH_RELEASE_KEY_ALIAS")
        if (releaseKeyPassword == null) add("ZH_RELEASE_KEY_PASSWORD")
    }
    require(missing.isEmpty()) { "Missing release signing environment: ${missing.joinToString()}" }
}

android {
    namespace = "dev.zhcode.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.zhcode.app"
        minSdk = 26
        targetSdk = 36
        versionCode = zhVersionCode
        versionName = zhVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseStorePath != null && releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null) {
            create("release") {
                storeFile = file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            val signing = signingConfigs.findByName("release")
            if (signing != null) signingConfig = signing
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/hostAssets"))
    lint { abortOnError = true }
}

val bundleHost by tasks.registering(Tar::class) {
    archiveFileName.set("zh-host.tar.gz")
    compression = Compression.GZIP
    destinationDirectory.set(layout.buildDirectory.dir("generated/hostAssets/host"))
    from(rootProject.file("host")) { into("host"); include("*.sh", "*.py") }
    from(rootProject.file("lane")) { into("lane"); include("zh_lane.cpp", "Makefile") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.named("preBuild") { dependsOn(bundleHost) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
