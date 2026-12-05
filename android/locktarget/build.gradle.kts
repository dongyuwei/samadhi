plugins {
    id("com.android.application")
}

android {
    namespace = "com.samadhi.locktarget"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.samadhi.locktarget"
        minSdk = 30
        targetSdk = 36
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
