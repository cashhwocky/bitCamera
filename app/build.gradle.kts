plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
 namespace = "com.bitdroid.camera"
 compileSdk = 35
 defaultConfig { applicationId = "com.bitdroid.camera"; minSdk = 30; targetSdk = 34; versionCode = 1; versionName = "0.1"; ndk { abiFilters += "arm64-v8a" } }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
}
dependencies {
 implementation("androidx.camera:camera-camera2:1.4.1")
 implementation("androidx.camera:camera-lifecycle:1.4.1")
 implementation("androidx.camera:camera-view:1.4.1")
 implementation("androidx.camera:camera-video:1.4.1")
 implementation("androidx.activity:activity-ktx:1.9.3")
 implementation("com.google.mediapipe:tasks-genai:0.10.27")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}