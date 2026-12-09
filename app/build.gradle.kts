import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing is optional: point `release.signing` in local.properties at a properties file with
// storeFile, storePassword, keyAlias and keyPassword. Without it, release builds are unsigned.
val signingProps: Properties? = rootProject.file("local.properties").takeIf { it.exists() }?.let { f ->
    val local = Properties().apply { f.inputStream().use { load(it) } }
    local.getProperty("release.signing")?.let { file(it) }?.takeIf { it.exists() }
        ?.let { sf -> Properties().apply { sf.inputStream().use { load(it) } } }
}

android {
    namespace = "app.pixelnav"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.pixelnav"
        minSdk = 35
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    signingConfigs {
        if (signingProps != null) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // Shizuku / hidden-API calls go through reflection, so no shrinking or obfuscation.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            // Same key as release (when available) so debug and release builds update over each other.
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
}
