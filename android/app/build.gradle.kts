plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "local.fortunelight.mobile"
    compileSdk = 35
    defaultConfig {
        applicationId = "local.fortunelight.mobile"
        minSdk = 26
        targetSdk = 35
        versionCode = 8
        versionName = "1.6.0"
        ndk {
            abiFilters += "arm64-v8a"
            if (!project.hasProperty("arm64Only")) abiFilters += listOf("armeabi-v7a", "x86", "x86_64")
        }
    }
    packaging.jniLibs.useLegacyPackaging = true
    // Desktop payloads inside the transitive JVM binding must not ship to phones.
    packaging.resources.excludes += setOf("darwin-*/**", "linux-*/**", "win32-*/**")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    testOptions.unitTests.all {
        // Conscrypt's desktop test socket inspects InetAddress; Android itself has no JPMS boundary.
        it.jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
        // The iroh JVM binding uses classfile 65. Android builds still use D8 and the normal JDK.
        rootProject.file(".tools").listFiles()?.firstOrNull { dir ->
            dir.isDirectory && dir.name.contains("jre21") && dir.resolve("bin/java.exe").exists()
        }?.let { dir -> it.executable = dir.resolve("bin/java.exe").absolutePath }
        it.inputs.property("testRelay", System.getenv("FORTUNE_TEST_RELAY") ?: "0")
        it.systemProperty("fortune.projectDir", rootProject.projectDir.absolutePath)
        it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        it.systemProperty("sun.net.client.defaultReadTimeout", "15000")
    }
}
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("computer.iroh:iroh-android:1.2.0")
    testImplementation("net.java.dev.jna:jna:5.15.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
