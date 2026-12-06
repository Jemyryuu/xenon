import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}

android {
  namespace = "dev.cinder.browser"
  compileSdk = 36

  defaultConfig {
    applicationId = "dev.cinder.browser.mcp"
    minSdk = 26
    targetSdk = 36
    versionCode = 9
    versionName = "0.9.0"
  }

  // The Chrome look is a variant, not a rewrite: `original` builds the stock
  // app unchanged, `chrome` layers src/chrome over it (resources, assets,
  // manifest and its own activity). Nothing in src/main knows about the skin.
  // Both flavors now version together; only the package suffix differs.
  flavorDimensions += "skin"
  productFlavors {
    create("original") {
      dimension = "skin"
    }
    create("chrome") {
      dimension = "skin"
      applicationIdSuffix = ".chrome"
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    buildConfig = true
  }

  testOptions {
    unitTests.isReturnDefaultValues = true
  }
}

base {
  archivesName.set("cinder-mcp-browser-v0.9.0")
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_17)
  }
}

dependencies {
  implementation("androidx.webkit:webkit:1.19.0-alpha02")
  testImplementation("junit:junit:4.13.2")
}
