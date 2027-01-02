plugins { id("com.android.application") }
android {
    namespace = "dev.n2k02.networkcore.lan.smoke"
    compileSdk = 35
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.n2k02.networkcore.lan.smoke"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    packaging.jniLibs.keepDebugSymbols += setOf("**/libn2k02_networkcore_lan.so")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
// Deliberately consume the exact built AAR rather than project classes.
dependencies { implementation(files("../library/build/outputs/aar/library-release.aar")) }
tasks.named("preBuild") { dependsOn(":library:assembleRelease") }
