plugins { id("com.android.application") }

android {
    namespace = "org.blindpilot.android"
    compileSdk = 37
    defaultConfig {
        applicationId = "org.blindpilot.android"
        minSdk = 28
        targetSdk = 37
        versionCode = 15
        versionName = "0.11.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
    }
    ndkVersion = "27.3.13750724"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "4.1.2" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
    // PRoot is a program, and Android runs programs only from the extracted library folder.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libproot*.so" } }
    testOptions { unitTests.isIncludeAndroidResources = true }
    // English-only first release; ChromeOS is not a target.
    lint { disable += setOf("SetTextI18n", "ChromeOsAbiSupport") }
    // GitHub runners: the owner key sits outside ~/.android, so the release workflow names it.
    signingConfigs { getByName("debug") { System.getenv("ANDROID_RELEASE_KEYSTORE")?.let { storeFile = file(it) } } }
    // Release shares the debug key so updates install over existing builds, keeping saved accounts.
    buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") } }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.0")
}

// Robolectric downloads Android itself while the tests start, without a retry, and every test class fails when that
// download does. Gradle fetches it instead, from the repositories in settings.gradle.kts, and the runners keep its cache.
// The versions belong to the Robolectric version and the sdk of the tests: change them together.
val robolectricAndroid = listOf("15-robolectric-13954326-i7", "9-robolectric-4913185-2-i7").map { version ->
    // Apart, or Gradle would keep only the newest.
    configurations.detachedConfiguration(dependencies.create("org.robolectric:android-all-instrumented:$version")).apply { isTransitive = false }
}
val robolectricFiles = tasks.register<Sync>("robolectricFiles") {
    from(robolectricAndroid)
    into(layout.buildDirectory.dir("robolectric"))
}
tasks.withType<Test>().configureEach {
    dependsOn(robolectricFiles)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric").get().asFile.path)
}
