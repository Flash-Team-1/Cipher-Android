plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
android {
  namespace = "org.flash.cipher.admin"
  compileSdk = 35
  defaultConfig {
    applicationId = "org.flash.cipher.admin"
    minSdk = 26; targetSdk = 35; versionCode = 11; versionName = "1.10"
    buildConfigField("String", "SUPABASE_URL", "\"https://eeupzggcyoivbgnzpfwm.supabase.co\"")
    buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", "\"sb_publishable_9woIwFggXaLeKnC_4lb3dQ_RRL0pjTA\"")
  }
  buildTypes { release { isMinifyEnabled = false } }
  buildFeatures { compose = true; buildConfig = true }
  compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
  kotlinOptions { jvmTarget = "17" }
}
dependencies {
  implementation(platform("androidx.compose:compose-bom:2024.09.03"))
  implementation("androidx.activity:activity-compose:1.9.2")
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.ui:ui")
  implementation("androidx.compose.foundation:foundation")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
