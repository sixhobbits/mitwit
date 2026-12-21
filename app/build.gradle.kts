import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing is configured in signing.properties (not in git):
//   storeFile=/path/to/release.jks
//   storePassword=...
//   keyAlias=...
//   keyPassword=...
val signing = Properties().apply {
    val f = rootProject.file("signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "app.scanwatch"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.scanwatch"
        minSdk = 33
        targetSdk = 36
        versionCode = 7
        versionName = "0.7"
    }

    signingConfigs {
        if (signing.containsKey("storeFile")) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    // MapCropTest needs a real map: ./gradlew testDebugUnitTest -Pmitwit.testMap=/path/to/berlin.map
    testOptions.unitTests.all { t ->
        (project.findProperty("mitwit.testMap") as String?)?.let { t.systemProperty("mitwit.testMap", it) }
        (project.findProperty("mitwit.testRun") as String?)?.let { t.systemProperty("mitwit.testRun", it) }
        (project.findProperty("mitwit.svg") as String?)?.let { t.systemProperty("mitwit.svg", it) }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Offline vector maps for run routes (LGPL); renders .map files on the phone, no network.
    implementation("org.mapsforge:mapsforge-map-android:0.25.0")
    implementation("org.mapsforge:mapsforge-themes:0.25.0")
    testImplementation("junit:junit:4.13.2")
}
