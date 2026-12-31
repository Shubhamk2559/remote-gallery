plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
android {
 namespace = "rga"; compileSdk = 35
 defaultConfig { applicationId = "rga.remotegallery.cloud"; buildConfigField("String", "SERVER_URL", "\"${System.getenv("RG_SERVER_URL") ?: ""}\""); minSdk = 29; targetSdk = 35; versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 1; versionName = "1.0" }
 val keystore = System.getenv("RG_KEYSTORE")
 if (keystore != null) signingConfigs.create("release") {
  storeFile = file(keystore); storePassword = System.getenv("RG_STORE_PASSWORD")
  keyAlias = System.getenv("RG_KEY_ALIAS"); keyPassword = System.getenv("RG_KEY_PASSWORD")
 }
 buildTypes { release { signingConfig = signingConfigs.findByName("release") } }
 buildFeatures { compose = true; buildConfig = true }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
}
dependencies {
 testImplementation("junit:junit:4.13.2"); testImplementation("org.json:json:20240303")
 implementation(platform("androidx.compose:compose-bom:2024.10.01"))
 implementation("androidx.compose.material3:material3")
 implementation("androidx.activity:activity-compose:1.9.3")
 implementation("com.squareup.okhttp3:okhttp:4.12.0")
 implementation("com.journeyapps:zxing-android-embedded:4.3.0")
 implementation("androidx.compose.material:material-icons-core")
 implementation("androidx.work:work-runtime-ktx:2.9.1")
 implementation("io.coil-kt:coil-compose:2.7.0")
 implementation("androidx.media3:media3-exoplayer:1.4.1")
 implementation("androidx.media3:media3-ui:1.4.1")
}
