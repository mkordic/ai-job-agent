plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
}
android {
    namespace = "jobs.agent.android"
    compileSdk = 36
    val serverClientId = providers.gradleProperty("googleServerClientId")
        .orElse(providers.environmentVariable("GOOGLE_SERVER_CLIENT_ID")).orElse("")
    // The backend the app talks to. Debug builds default to a backend reached over adb reverse on the device.
    val apiBaseUrl = providers.gradleProperty("apiBaseUrl").orElse(providers.environmentVariable("JOB_AGENT_API_URL"))
        .orElse("http://localhost:8080").get().trimEnd('/')
    require(Regex("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?|http://localhost(:[0-9]{1,5})?").matches(apiBaseUrl)) {
        "apiBaseUrl must be https://host[:port], or http://localhost[:port] for development"
    }
    defaultConfig {
        applicationId = "jobs.agent.android"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        resValue("string", "google_server_client_id", serverClientId.get())
        resValue("string", "api_base_url", apiBaseUrl)
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(project(":shared"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
}
