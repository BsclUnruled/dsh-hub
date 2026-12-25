import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.ktfmt)
}

repositories {
  google()
  mavenCentral()
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

android {
  ndkVersion = "23.1.7779620"
  compileSdk = providers.gradleProperty("androidCompileSdk").get().toInt()

  defaultConfig {
    applicationId = "com.dshhub.app"
    minSdk = 26
    targetSdk = providers.gradleProperty("androidApiLevel").get().toInt()

    versionCode = computeVersionCode()
    versionName = getVersionProperty("VERSION_LONG")
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    buildConfigField(
        "boolean",
        "USE_GOOGLE_DNS_FALLBACK",
        getLocalProperty("tailscale.useGoogleDnsFallback", "true"),
    )
    val defaultDshUrl = (System.getenv("DEFAULT_DSH_URL") ?: "http://100.64.0.1:3081").replace("\"", "")
    buildConfigField("String", "DEFAULT_DSH_SERVER", "\"$defaultDshUrl\"")
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  lint {
    warningsAsErrors = false
    abortOnError = false
  }

  val ciKeystoreFile = System.getenv("KEYSTORE_FILE")?.let { file(it) }
  if (ciKeystoreFile != null && ciKeystoreFile.exists()) {
    signingConfigs {
      create("ciKeystore") {
        storeFile = ciKeystoreFile
        storePassword = System.getenv("KEYSTORE_PASSWORD")
        keyAlias = System.getenv("KEY_ALIAS") ?: "dshhub"
        keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD")
      }
    }
    buildTypes.getByName("debug").signingConfig = signingConfigs.getByName("ciKeystore")
  }

  buildFeatures {
    buildConfig = true
    compose = true
  }

  flavorDimensions += "version"
  namespace = "com.tailscale.ipn"

  buildTypes {
    debug { manifestPlaceholders["leanbackRequired"] = isTV() }

    release {
      manifestPlaceholders["leanbackRequired"] = isTV()
      isMinifyEnabled = true
      isShrinkResources = true

      proguardFiles(
          getDefaultProguardFile("proguard-android-optimize.txt"),
          "proguard-rules.pro",
      )
    }
  }
}

dependencies {
  // Android dependencies.
  implementation(libs.androidx.fragment)
  implementation(libs.androidx.core)
  implementation(libs.androidx.coreKtx)
  implementation(libs.androidx.browser)
  implementation("androidx.webkit:webkit:1.10.0")
  implementation(libs.androidx.security.crypto)
  implementation(libs.androidx.work.runtime)
  implementation(libs.androidx.work.runtimeKtx)

  // Kotlin dependencies.
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.core)
  runtimeOnly(libs.kotlinx.coroutines.android)
  implementation(libs.kotlin.stdlib)
  implementation(libs.kotlin.reflect)

  // Compose dependencies.
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons)
  implementation(libs.androidx.compose.ui)
  debugImplementation(libs.androidx.compose.ui.tooling)
  implementation(libs.androidx.compose.ui.toolingPreview)
  implementation(libs.androidx.lifecycle.viewmodel.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.core.splashscreen)
  implementation(libs.androidx.compose.animation)

  // Navigation dependencies.
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.navigation.ui)

  // Supporting libraries.
  implementation(libs.coil.compose)
  implementation(libs.coil.network.okhttp)
  implementation(libs.zxing.core)
  implementation(libs.vico.compose)
  implementation(libs.vico.composeM3)

  // QR scanner for DSH login.
  implementation("com.journeyapps:zxing-android-embedded:4.3.0")

  // Tailscale dependencies.
  implementation(files("libs/libtailscale.aar"))

  // Integration tests.
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.ext.junitKtx)
  androidTestImplementation(libs.androidx.test.espresso.core)
  androidTestImplementation(libs.androidx.test.uiautomator)
  androidTestImplementation(libs.junit)

  // Unit tests.
  testImplementation(libs.junit)
  testImplementation(libs.mockito.core)
  testImplementation(libs.mockito.kotlin)
  testImplementation(libs.kotlinx.coroutines.test)
}

fun getLocalProperty(key: String, defaultValue: String): String {
  return try {
    val properties = Properties()
    project.file("local.properties").inputStream().use(properties::load)
    properties.getProperty(key) ?: defaultValue
  } catch (_: Throwable) {
    defaultValue
  }
}

fun getVersionProperty(key: String): String {
  val versionProperties = Properties()
  project.file("../tailscale.version").inputStream().use(versionProperties::load)

  return versionProperties.getProperty(key).replace(Regex("^\"|\"$"), "")
}

fun computeVersionCode(): Int {
  val baseProperty = project.findProperty("VERSION_CODE_BASE")

  val base = baseProperty?.toString()?.toLong() ?: ((System.currentTimeMillis() / 60_000L) * 10L)

  val platform = if (isTV()) 1 else 0
  return (base + platform).toInt()
}

fun isTV(): Boolean {
  return project.findProperty("PLATFORM")?.toString() == "tv"
}
