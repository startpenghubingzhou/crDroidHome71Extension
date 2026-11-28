plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.phbz.crdroidhome71extension"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.phbz.crdroidhome71extension"
        minSdk = 30
        targetSdk = 30
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    lint {
        // 明确禁用与 Google Play 上架相关的 targetSdk 检查
        disable += "ExpiredTargetSdkVersion"
    }


    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
}