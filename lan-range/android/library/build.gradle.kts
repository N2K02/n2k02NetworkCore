plugins { id("com.android.library") }

val rustOutput = layout.buildDirectory.dir("generated/rust/jniLibs")
val buildLanNative by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir.parentFile)
    commandLine("python3", "build-android.py", rustOutput.get().asFile.absolutePath)
    inputs.files(fileTree(rootProject.projectDir.parentFile) {
        include("Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "src/**", "jni/Cargo.toml", "jni/Cargo.lock", "jni/src/**", "build-android.py")
    })
    outputs.dir(rustOutput)
}
android {
    namespace = "dev.n2k02.networkcore.lan"
    compileSdk = 35
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main").jniLibs.srcDir(rustOutput.get().asFile)
    // The native build already strips; avoid post-link transformations.
    packaging.jniLibs.keepDebugSymbols += setOf("**/libn2k02_networkcore_lan.so")
}
tasks.matching {
    it.name == "preBuild" || it.name.endsWith("JniLibFolders") || it.name.endsWith("NativeLibs")
}.configureEach { dependsOn(buildLanNative) }
