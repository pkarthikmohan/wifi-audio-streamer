plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.wifiaudiostreamer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.wifiaudiostreamer"
        minSdk = 29
        targetSdk = 34
        versionCode = 4
        versionName = "2.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    
    // WebRTC - REMOVED (Replaced with native AudioRecord/AudioTrack)
    // implementation("io.getstream:stream-webrtc-android:1.3.10")
    
    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // ZXing: QR code generation (offline, no internet needed)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
}

// Package the same pairing client that GitHub Pages serves under docs/.
val bundleBrowser by tasks.registering(Sync::class) {
    from(rootProject.file("docs")) {
        into("browser")
    }
    into(layout.buildDirectory.dir("generated/browserAssets"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/browserAssets"))
tasks.named("preBuild") { dependsOn(bundleBrowser) }
