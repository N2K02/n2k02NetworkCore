plugins { id("com.android.application") }
android {
    namespace = "dev.n2k02.networkcore.updatersmoke"
    compileSdk = 35
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.n2k02.networkcore.updatersmoke"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(files("../updater-core/build/outputs/aar/updater-core-release.aar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.10")
}
tasks.named("preBuild") { dependsOn(":updater-core:assembleRelease") }
