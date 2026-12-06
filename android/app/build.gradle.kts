plugins {
    id("com.google.gms.google-services") version "4.4.4"
    id("com.android.application")
    id("org.jetbrains.kotlin.android") version "2.2.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
}

val taskTimeoutSeconds = providers.gradleProperty("agentTaskTimeoutSeconds").orElse("95").get().toIntOrNull()
require(taskTimeoutSeconds != null && taskTimeoutSeconds in 5..600) {
    "agentTaskTimeoutSeconds must be an integer between 5 and 600."
}
val routineFcmPrimary = providers.gradleProperty("agenticRoutineFcmPrimary").orElse("false").get().toBooleanStrict()

val releaseSigning = listOf("STORE_FILE", "STORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD")
    .associateWith { providers.environmentVariable("AGENTICDROID_RELEASE_$it").orNull }
require(releaseSigning.values.none { !it.isNullOrBlank() } || releaseSigning.values.all { !it.isNullOrBlank() }) {
    "Provide all four AGENTICDROID_RELEASE signing variables together."
}

android {
    namespace = "com.agenticdroid"
    compileSdk = 36
    testBuildType = providers.gradleProperty("agenticTestBuildType").orElse("debug").get()

    defaultConfig {
        applicationId = "com.agenticdroid"
        minSdk = 34
        targetSdk = 36
        versionCode = 40
        versionName = "0.1.39"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("int", "AGENT_TASK_TIMEOUT_SECONDS", taskTimeoutSeconds.toString())
        buildConfigField("boolean", "ROUTINE_FCM_PRIMARY", routineFcmPrimary.toString())
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    if (!releaseSigning.getValue("STORE_FILE").isNullOrBlank()) {
        val teamKey = signingConfigs.create("teamRelease") {
            storeFile = file(requireNotNull(releaseSigning.getValue("STORE_FILE")))
            storePassword = releaseSigning.getValue("STORE_PASSWORD")
            keyAlias = releaseSigning.getValue("KEY_ALIAS")
            keyPassword = releaseSigning.getValue("KEY_PASSWORD")
        }
        buildTypes.getByName("release").signingConfig = teamKey
    }
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation(platform("com.google.firebase:firebase-bom:34.7.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-messaging")
    implementation("androidx.credentials:credentials:1.5.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation(platform("androidx.compose:compose-bom:2025.10.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    debugImplementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
