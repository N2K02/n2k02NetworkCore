plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "dev.n2k02.networkcore"
    compileSdk = 35
    defaultConfig { minSdk = 26; consumerProguardFiles("consumer-rules.pro") }
    sourceSets.getByName("main") {
        java.srcDir(layout.buildDirectory.dir("generated/updater-sources"))
        jniLibs.srcDir(layout.buildDirectory.dir("generated/updater-jni"))
        manifest.srcFile("../core/src/main/AndroidManifest.xml")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
val nativeTarget = providers.gradleProperty("updaterNativeTarget")
val stageUpdaterCore = tasks.register<Exec>("stageUpdaterCore") {
    val script = rootProject.file("stage-updater-core.py")
    val shared = rootProject.file("core/src/main/java/dev/n2k02/networkcore")
    val generatedSources = layout.buildDirectory.dir("generated/updater-sources")
    val generatedJni = layout.buildDirectory.dir("generated/updater-jni")
    inputs.file(script)
    inputs.dir(shared)
    // The four binaries are produced by the preceding native build/strip step.
    // Re-stage each invocation rather than reusing an unverified stale native image.
    outputs.upToDateWhen { false }
    doFirst {
        commandLine("python3", script.absolutePath, shared.absolutePath,
            generatedSources.get().asFile.absolutePath, generatedJni.get().asFile.absolutePath,
            nativeTarget.get())
    }
}
tasks.named("preBuild") { dependsOn(stageUpdaterCore) }
