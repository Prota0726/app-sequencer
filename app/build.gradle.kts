plugins { id("com.android.application") }

android {
    namespace = "com.tawheedxd.appsequencer"
    compileSdk = 36
    defaultConfig {
        applicationId = providers.gradleProperty("validationApplicationId").orElse("com.tawheedxd.appsequencer").get()
        minSdk = 27
        targetSdk = 36
        versionCode = 6
        versionName = "1.4"
        testInstrumentationRunner = "com.tawheedxd.appsequencer.CoreTests"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
