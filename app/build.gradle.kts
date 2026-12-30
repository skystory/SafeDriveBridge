plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.optech.safedrivebridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.optech.safedrivebridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 16
        versionName = "1.0.15"
    }

    signingConfigs {
        // keystore/debug.keystore 가 있으면 그 키로 서명한다. (PC 가 바뀌어도 같은 서명 → 덮어쓰기 설치 가능)
        // 없으면(git 에서 새로 받은 경우 등) 안드로이드 기본 debug 키(~/.android/debug.keystore)를 쓴다.
        // keystore 폴더는 .gitignore 로 저장소에 올리지 않는다.
        val sharedDebugKeystore = rootProject.file("keystore/debug.keystore")
        if (sharedDebugKeystore.exists()) {
            getByName("debug") {
                storeFile = sharedDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        dataBinding = true
        buildConfig = true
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
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    implementation(libs.kotlinx.coroutines.android)

    // Tmap UISDK & runtime peer dependencies
    implementation(libs.tmap.ui.sdk)
    implementation(libs.flatbuffers.java)
    implementation(libs.gson)
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.gson) {
        exclude(group = "com.google.code.gson", module = "gson")
    }
    implementation(libs.retrofit.adapter.rxjava2)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.play.services.location)
    implementation(libs.glide)
    implementation(libs.lottie)
    implementation(libs.okio)

    testImplementation(libs.junit)
}
