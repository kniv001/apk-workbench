plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "io.github.kniv001.apkworkbench"
    compileSdk = libs.versions.compileSdk.get().toInt()
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        applicationId = "io.github.kniv001.apkworkbench"
        minSdk = 26
        targetSdk = 36
        val dexBrowser = providers.gradleProperty("dexBrowser").orNull?.toBooleanStrict() ?: true
        buildConfigField("boolean", "DEX_BROWSER", dexBrowser.toString())
        val soBrowser = providers.gradleProperty("soBrowser").orNull?.toBooleanStrict() ?: true
        buildConfigField("boolean", "SO_BROWSER", soBrowser.toString())
        val jniBrowser = providers.gradleProperty("jniBrowser").orNull?.toBooleanStrict() ?: true
        buildConfigField("boolean", "JNI_BROWSER", (jniBrowser && dexBrowser && soBrowser).toString())
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Only this opt-in package may reach the Go service. Keep debug and release offline.
    buildTypes {
        create("plan") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".plan"
            matchingFallbacks += "debug"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The Android bytecode target is independent of the JDK that runs Gradle.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val composeBom = platform(libs.compose.bom)
    val coroutinesBom = platform(libs.coroutines.bom)
    implementation(coroutinesBom)
    implementation(composeBom)
    implementation(libs.apksig)
    implementation(libs.dexlib)
    implementation(libs.activity.compose)
    implementation(libs.viewmodel)
    implementation(libs.coroutines.android)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)

    testImplementation(libs.junit)
    androidTestImplementation(coroutinesBom)
    androidTestImplementation(composeBom)
    androidTestImplementation(libs.compose.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.runner)
    androidTestImplementation(libs.espresso.core)
}
