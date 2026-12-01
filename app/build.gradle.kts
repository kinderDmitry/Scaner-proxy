import java.io.File
import java.net.URL
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

private const val LIBBOX_VERSION = "1.14.6"
private const val LIBBOX_AAR_SHA256 = "bac5c1d8e2f0c47cf3a9baa64250e8b5fd4a6075c0a41846df31006c1698ba95"

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

val libboxAar = layout.projectDirectory.file("libs/libbox.aar")
val downloadLibboxAar by tasks.registering {
    outputs.file(libboxAar)
    outputs.upToDateWhen {
        libboxAar.asFile.isFile && sha256Hex(libboxAar.asFile) == LIBBOX_AAR_SHA256
    }
    doLast {
        val target = libboxAar.asFile
        target.parentFile.mkdirs()
        val partial = File(target.parentFile, "${target.name}.part")
        try {
            val connection = URL(
                "https://github.com/singbox-android/libbox/releases/download/$LIBBOX_VERSION/libbox.aar"
            ).openConnection().apply {
                connectTimeout = 30_000
                readTimeout = 180_000
            }
            connection.getInputStream().use { input ->
                partial.outputStream().use { output -> input.copyTo(output) }
            }
            val actualSha256 = sha256Hex(partial)
            check(actualSha256 == LIBBOX_AAR_SHA256) {
                "libbox $LIBBOX_VERSION SHA-256 mismatch: $actualSha256"
            }
            partial.copyTo(target, overwrite = true)
        } finally {
            partial.delete()
        }
    }
}

android {
    namespace = "com.happ.proxyfinder"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.happ.proxyfinder"
        minSdk = 24
        targetSdk = 35
        // The current target device is ARM64; omit unused native ABIs from the APK.
        ndk { abiFilters += "arm64-v8a" }
        // CI supplies a strictly increasing build number so Android accepts
        // each APK as an in-place update of the previously installed version.
        versionCode = providers.gradleProperty("appVersionCode").orElse("16").get().toInt()
        versionName = "1.11.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Native sing-box engine for protocol-complete, real outbound verification.
    // libbox is GPL-3.0; corresponding application source is published with this repository.
    implementation(files(libboxAar).builtBy(downloadLibboxAar))

    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    // Use the real org.json implementation in local JVM tests; Android stubs throw "not mocked".
    testImplementation("org.json:json:20240303")
}
