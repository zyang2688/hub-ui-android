import java.util.Properties

plugins { id("com.android.application") }

// 签名密钥不放在项目里：~/.hub-ui-android/signing.properties，或者 HUB_UI_ANDROID_SIGNING 指的文件（storeFile、storePassword、keyAlias、keyPassword）
val signing = Properties().apply {
    val file = File(System.getenv("HUB_UI_ANDROID_SIGNING") ?: (System.getProperty("user.home") + "/.hub-ui-android/signing.properties"))
    if (file.exists()) file.inputStream().use { load(it) }
}

// 版本号在 version.properties，build.sh publish 每次加一
val version = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }

android {
    namespace = "io.github.zyang2688.hubui.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.zyang2688.hubui"
        minSdk = 29
        targetSdk = 36
        versionCode = version.getProperty("code").toInt()
        versionName = "1.${version.getProperty("code").toInt() - 1}"
        ndk { abiFilters += "arm64-v8a" }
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
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(files("libs/core.aar")) // 由 core/ 编译出来，见 build.sh
    implementation("androidx.webkit:webkit:1.17.1")
    implementation("androidx.core:core:1.17.0")
}
