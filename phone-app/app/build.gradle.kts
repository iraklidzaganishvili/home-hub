import java.util.Properties

plugins {
    id("com.android.application") version "9.5.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21"
}

val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}
fun literal(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n") + "\""

android {
    namespace = "com.ikohub"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.ikohub"
        minSdk = 31
        targetSdk = 37
        versionCode = 22
        versionName = "1.9.4"
        // Endpoints come from local.properties (hub.url, pc.url, cbox.laptop.url, api.token); the
        // fallbacks are placeholders. Over plain HTTP only Tailscale addresses are accepted (Api.kt baseUrl).
        for ((field, key, fallback) in listOf(
            Triple("HUB_URL", "hub.url", "https://hub.example.invalid"),
            Triple("PC_URL", "pc.url", "https://pc.example.invalid"),
            // 1.9.2 "Run on" → laptop: the laptop agent (pc-agent in cbox-only mode), same token as the PC.
            Triple("CBOX_LAPTOP_URL", "cbox.laptop.url", "https://laptop.example.invalid"),
            Triple("API_TOKEN", "api.token", "")
        )) {
            buildConfigField("String", field, literal(local.getProperty(key, fallback)))
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Release signing only when a local keystore is present (not part of the repository).
    val keystore = rootProject.file("keystore/release.p12")
    if (keystore.isFile) {
        val releaseSigning = signingConfigs.create("localRelease") {
            storeFile = keystore
            storePassword = local.getProperty("keystore.password")
            keyAlias = local.getProperty("keystore.alias", "release")
            keyPassword = storePassword
            storeType = "PKCS12"
        }
        buildTypes.getByName("release").signingConfig = releaseSigning
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Robolectric + Compose UI tests (test scope only): Android resources for the JVM test runtime.
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.11.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.0")
    implementation(project(":termux-terminal"))
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    testImplementation(platform("androidx.compose:compose-bom:2025.11.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.16")
}
