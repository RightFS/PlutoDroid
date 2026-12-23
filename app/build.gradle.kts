plugins {
    id("com.android.application") version "8.12.0"
    id("org.jetbrains.kotlin.android") version "2.1.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.20"
}
android {
    namespace = "org.plutodroid"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    defaultConfig {
        applicationId = "org.plutodroid"
        testInstrumentationRunner = "org.plutodroid.ArchiveCheck"
        minSdk = 26
        targetSdk = 36
        versionCode = 14
        versionName = "0.17.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { compose = true; buildConfig = true }
    packaging.jniLibs.useLegacyPackaging = true
    sourceSets["main"].jniLibs.srcDir("build/decoder/libs")
    sourceSets["main"].jniLibs.srcDir("build/audio")
    sourceSets["main"].jniLibs.srcDir("build/dvb-libs")
    sourceSets["main"].jniLibs.srcDir("build/tv-libs")
    sourceSets["main"].assets.srcDir("build/tv-data")
}
val decoder by tasks.registering(Exec::class) {
    inputs.files("../tools/build-decoder.sh","../tools/disable-rtltcp-output.patch","../tools/generic-remote-timing.patch")
    outputs.file("build/decoder/libs/arm64-v8a/librtl433.so")
    environment("ANDROID_HOME",android.sdkDirectory)
    commandLine("bash","../tools/build-decoder.sh")
}
tasks.named("preBuild") { dependsOn(decoder) }
dependencies {
    implementation("org.videolan.android:libvlc-all:3.7.8")
    implementation("androidx.concurrent:concurrent-futures:1.2.0")
    implementation(platform("androidx.compose:compose-bom:2026.03.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.foundation:foundation:1.10.5")
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
val audioDsp by tasks.registering(Exec::class) {
    inputs.dir("src/main/cpp")
    inputs.file("../tools/build-audio.sh")
    outputs.file("build/audio/arm64-v8a/libplutoaudio.so")
    environment("ANDROID_HOME",android.sdkDirectory)
    commandLine("bash","../tools/build-audio.sh")
}
tasks.named("preBuild") { dependsOn(audioDsp) }
val dvb by tasks.registering(Exec::class) {
    inputs.file("../tools/build-dvb.sh")
    outputs.file("build/dvb-libs/arm64-v8a/libleandvb.so")
    environment("ANDROID_HOME",android.sdkDirectory)
    commandLine("bash","../tools/build-dvb.sh")
}
tasks.named("preBuild") { dependsOn(dvb) }
val dtmb by tasks.registering(Exec::class) {
    inputs.files("../tools/build-dtmb.sh","../tools/dtmb-pipe.cpp")
    outputs.dirs("build/tv-libs","build/tv-data")
    environment("ANDROID_HOME",android.sdkDirectory)
    commandLine("bash","../tools/build-dtmb.sh")
}
tasks.named("preBuild") { dependsOn(dtmb) }
