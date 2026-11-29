import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
}

// Misma clave de firma que la app del teléfono: el reloj y el teléfono solo se
// hablan (Wearable Data Layer) si las dos apps tienen el mismo id y la misma firma.
val keystoreProps = Properties().apply {
  val f = rootProject.file("keystore.properties")
  if (f.exists()) f.inputStream().use { load(it) }
}

android {
  namespace = "com.ruffs.wear"
  compileSdk = 37

  defaultConfig {
    applicationId = "com.ruffs.companion"   // igual que la app del teléfono
    minSdk = 30                              // Wear OS 3 o superior (Wear OS 5 = Android 14)
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }

  signingConfigs {
    if (keystoreProps.getProperty("storeFile") != null) {
      create("release") {
        storeFile = file(keystoreProps.getProperty("storeFile"))
        storePassword = keystoreProps.getProperty("storePassword")
        keyAlias = keystoreProps.getProperty("keyAlias")
        keyPassword = keystoreProps.getProperty("keyPassword")
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    buildConfig = true
  }
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.ktx)
  // Las librerías de Wear traen un fragment antiguo; registerForActivityResult necesita ≥ 1.3
  implementation(libs.androidx.fragment.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.play.services.wearable)
  implementation(libs.androidx.wear)
  implementation(libs.androidx.wear.input)
  implementation(libs.androidx.wear.tiles)
  implementation(libs.androidx.wear.protolayout)
  implementation(libs.androidx.concurrent.futures)
  implementation(libs.androidx.wear.complications)
}
