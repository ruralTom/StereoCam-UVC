plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.meuapp3d"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.meuapp3d"
        minSdk = 21
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        
        ndk {
            abiFilters.add("armeabi-v7a")
            abiFilters.add("arm64-v8a")
        }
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
    
    // User requested dependencies - switching to a working fork
    implementation("com.serenegiant:common:2.12.4")
    // implementation("com.github.saki4510t:UVCCamera:master-SNAPSHOT")
    // implementation("com.github.jiangdongguo:AndroidUSBCamera:3.3.1") // This version failed
    implementation("com.github.jiangdongguo:AndroidUSBCamera:2.3.4")

    // Fix for "Targeting S+" crash caused by transitive WorkManager < 2.7.0
    implementation("androidx.work:work-runtime-ktx:2.7.1")
}
