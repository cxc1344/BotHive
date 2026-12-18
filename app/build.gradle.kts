plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.opengrok"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.opengrok"
        minSdk = 26
        targetSdk = 35
        versionCode = 103
        versionName = "0.9.2-hotfix.11"
        manifestPlaceholders["bixAppLabel"] = "@string/app_name"
    }
    // Fixed signing for CI builds: when KEYSTORE_FILE points at an existing file, builds are
    // signed with the project keystore (provided through CI secrets) so a new build installs
    // over the previous one. Without it (forks, local builds) the default debug key is used.
    // A preview installs alongside the regular app and never reads signing secrets.
    val relaySideBySide = providers.gradleProperty("bixRelaySandboxPreview").orNull == "true"
    val bixPreview = relaySideBySide || providers.gradleProperty("bixPreview").orNull == "true"
    val ciKeystore = if (bixPreview) null else System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() && file(it).exists() }
    if (ciKeystore != null) {
        signingConfigs {
            create("ci") {
                storeFile = file(ciKeystore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        debug {
            if (bixPreview) {
                applicationIdSuffix = if (relaySideBySide) ".relaysandbox" else ".debug"
                versionNameSuffix = if (relaySideBySide) "-relay-sandbox" else "-bix-preview"
                if (relaySideBySide) manifestPlaceholders["bixAppLabel"] = "BotHive 转交测试"
            }
            if (ciKeystore != null) signingConfig = signingConfigs.getByName("ci")
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (ciKeystore != null) signingConfigs.getByName("ci") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach { exclude("app/bothive/**") }

/** Optional Android/Compose regression suite. Does not change either runtime classpath. */
if (providers.gradleProperty("bixUiTests").orNull == "true") {
    android {
        testOptions.unitTests.isIncludeAndroidResources = true
        sourceSets["test"].java.srcDir("src/bixTest/java")
    }
    dependencies {
        testImplementation("org.robolectric:robolectric:4.14.1")
        testImplementation("androidx.compose.ui:ui-test-junit4")
        testImplementation("androidx.test:core-ktx:1.6.1")
    }
    tasks.withType<Test>().configureEach {
        maxHeapSize = "2g"
        if (name == "testDebugUnitTest" && providers.environmentVariable("BIX_TEST_APK").isPresent) {
            mustRunAfter(":app:assembleDebug")
            outputs.upToDateWhen { false }
        }
        systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        for (name in listOf("https.proxyHost", "https.proxyPort", "javax.net.ssl.trustStore")) {
            System.getProperty(name)?.let { systemProperty(name, it) }
        }
    }
}

// SHA-256 pinned, unmodified upstream files are build inputs, never fetched by a 64-bit handset.
// Keep the large binaries out of Git. A cold build fetches only the pinned archives over HTTPS.
val bixAssets = layout.buildDirectory.dir("generated/bixRuntime/assets")
val bixCache = providers.gradleProperty("bixRuntimeCache").orNull?.let { rootProject.file(it) }
    ?: gradle.gradleUserHomeDir.resolve("caches/bothive/runtime")
val prepareBixRuntime by tasks.registering(Exec::class) {
    val fetcher = rootProject.file("tools/fetch_bix_runtime.py")
    inputs.files(fetcher, rootProject.file("tools/bix-runtime.lock.json"),
        rootProject.file("THIRD_PARTY_NOTICES.md"), rootProject.file("licenses/GPL-2.0.txt"))
    outputs.dir(bixAssets)
    outputs.upToDateWhen { false } // recheck staged payloads even when their timestamps match
    // The downloader does not need access to any CI signing configuration.
    setEnvironment(environment.filterKeys { !it.startsWith("KEYSTORE_") && it != "KEY_ALIAS" && it != "KEY_PASSWORD" })
    commandLine("python3", fetcher, "--cache", bixCache, "--out", bixAssets.get().asFile)
    if (gradle.startParameter.isOffline) args("--offline")
}
android {
    sourceSets["main"].assets.srcDir(bixAssets)
    androidResources.noCompress += "bhpkg"
}
tasks.named("preBuild") { dependsOn(prepareBixRuntime) }
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(prepareBixRuntime)
}
