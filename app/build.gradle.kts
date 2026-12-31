import java.util.Base64
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// ─────────────────────────────────────────────────────────────────────────────
// 내장 기본 Tmap App Key (앱에 숨겨 둠)
//  - local.properties 의 tmap.default.key 에서 빌드할 때만 읽는다. (git·소스에 평문으로 남지 않게)
//  - XOR 로 섞은 뒤 Base64 로 BuildConfig 에 넣는다. APK 문자열을 뒤져도 평문 키가 보이지 않는다.
//    (완전한 보호가 아니라 추출을 늦추는 수준. 앱 실행 때 DefaultTmapKey.kt 가 되돌린다)
//  - 키를 넣지 않으면 빈 값이 들어가고, 앱은 기존처럼 개인 키 입력을 받는다.
// ─────────────────────────────────────────────────────────────────────────────
val localProperties = Properties().apply {
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) localPropertiesFile.inputStream().use { load(it) }
}
val builtInTmapAppKey: String = (localProperties.getProperty("tmap.default.key") ?: "").trim()

// 키를 섞는 고정 패드 (키와 함께 APK 에 들어가므로 암호가 아니라 난독화 용도. DefaultTmapKey 의 값과 같아야 한다)
val tmapKeyXorPad: List<Int> = listOf(
    0x4B, 0x7A, 0x19, 0x2C, 0x5E, 0x33, 0x61, 0x08,
    0x74, 0x1D, 0x46, 0x2F, 0x53, 0x6A, 0x11, 0x3C
)

// 키를 XOR 로 섞어 Base64 문자열로 만든다. (키가 없으면 빈 문자열)
val encodedBuiltInKeyBase64: String = run {
    val keyBytes = builtInTmapAppKey.toByteArray(Charsets.US_ASCII)
    val encodedBytes = ByteArray(keyBytes.size) { byteIndex ->
        (keyBytes[byteIndex].toInt() xor tmapKeyXorPad[byteIndex % tmapKeyXorPad.size]).toByte()
    }
    if (encodedBytes.isEmpty()) "" else Base64.getEncoder().encodeToString(encodedBytes)
}

android {
    namespace = "com.optech.safedrivebridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.optech.safedrivebridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 17
        versionName = "1.0.16"

        // 숨긴 기본 키(XOR→Base64). 앱 실행 때 DefaultTmapKey.kt 가 되돌린다. 키가 없으면 빈 문자열.
        buildConfigField("String", "TMAP_DEFAULT_KEY_ENC", "\"$encodedBuiltInKeyBase64\"")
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
