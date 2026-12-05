plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

android {
  namespace = "io.github.dongyuwei.samadhi"
  compileSdk = 36
  defaultConfig {
    applicationId = "io.github.dongyuwei.samadhi"
    minSdk = 30
    targetSdk = 36
    // CI passes -PversionName/-PversionCode (e.g. from git tag and run number).
    versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
    versionName = (project.findProperty("versionName") as String?) ?: "0.1.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    // Build stamp shown on the About screen: tag-version-hash-date.
    // CI passes -PgitTag/-PgitHash/-PbuildDate; local builds show only the version.
    fun prop(name: String) = (project.findProperty(name) as String?)?.trim().orEmpty()
    buildConfigField("String", "GIT_TAG", "\"${prop("gitTag")}\"")
    buildConfigField("String", "GIT_HASH", "\"${prop("gitHash")}\"")
    buildConfigField("String", "BUILD_DATE", "\"${prop("buildDate")}\"")
  }

  signingConfigs {
    getByName("debug") {
      // One fixed debug key, committed: builds from this repository — local or
      // CI — all carry the same signature, so an update installs over the
      // previous build. With an ephemeral key every release would force an
      // uninstall, which loses the vault and with it locked folders' keys.
      storeFile = rootProject.file("debug.keystore")
      storePassword = "samadhi-debug"
      keyAlias = "samadhi-debug"
      keyPassword = "samadhi-debug"
    }
    // Release signing from environment (CI decodes the keystore from repo
    // secrets); falls back to the debug key so the APK is always installable.
    create("release") {
      val ksPath = System.getenv("SAMADHI_KEYSTORE_PATH")
      val ksPass = System.getenv("SAMADHI_KEYSTORE_PASSWORD")
      val ksAlias = System.getenv("SAMADHI_KEY_ALIAS")
      if (ksPath != null && ksPass != null && ksAlias != null) {
        storeFile = file(ksPath)
        storePassword = ksPass
        keyAlias = ksAlias
        keyPassword = System.getenv("SAMADHI_KEY_PASSWORD") ?: ksPass
      }
    }
  }

  buildTypes {
    debug {
      // Its own package name, so a debug build installs next to a release one
      // instead of fighting over the signature, and never touches its data.
      applicationIdSuffix = ".debug"
      versionNameSuffix = "-debug"
    }
    release {
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = if (System.getenv("SAMADHI_KEYSTORE_PATH") != null) {
        signingConfigs.getByName("release")
      } else {
        signingConfigs.getByName("debug")
      }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    aidl = true
    buildConfig = true
    shaders = false
  }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.fragment)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation("androidx.compose.material:material-icons-core")

  // Fingerprint gate
  implementation(libs.androidx.biometric)

  // Privileged operations (suspend apps, toggle Wi-Fi / mobile data)
  implementation(libs.shizuku.api)
  implementation(libs.shizuku.provider)

  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)

  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)

  // Tests
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
}
