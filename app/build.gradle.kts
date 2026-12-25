plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "fr.dreadaxe.beeperveille"
    compileSdk = 35

    defaultConfig {
        applicationId = "fr.dreadaxe.beeperveille"
        minSdk = 26
        targetSdk = 35
        versionCode = 20
        versionName = "0.4.4"
    }

    buildFeatures { viewBinding = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn("testReleaseUnitTest")
}
