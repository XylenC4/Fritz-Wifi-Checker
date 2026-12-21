plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "de.testbench.wlan"
    compileSdk = 35
    defaultConfig {
        applicationId = "de.testbench.wlan"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

// the page is shared with the PC version: if ../index.html exists, copy it into the APK assets on every build
// (in this standalone repo app/src/main/assets/index.html is the page itself)
val copyPage by tasks.registering(Copy::class) {
    onlyIf { rootProject.file("../index.html").exists() }
    from(rootProject.file("../index.html"))
    into(layout.projectDirectory.dir("src/main/assets"))
}
tasks.named("preBuild") { dependsOn(copyPage) }
