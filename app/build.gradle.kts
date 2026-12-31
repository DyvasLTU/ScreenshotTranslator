import java.net.HttpURLConnection
import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.screenshottranslator.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.screenshottranslator.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 7
        versionName = "2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

fun pomExists(urlString: String): Boolean {
    fun requestCode(method: String, useRange: Boolean): Int {
        var current = urlString
        var redirects = 0
        while (redirects <= 3) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    instanceFollowRedirects = false
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "Gradle-TesseractResolver/2.0")
                    if (useRange) setRequestProperty("Range", "bytes=0-0")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location") ?: return code
                    current = URL(URL(current), location).toString()
                    redirects++
                    continue
                }
                val contentType = conn.contentType?.lowercase() ?: ""
                if (code in 200..299 && contentType.contains("text/html")) {
                    return 404
                }
                return code
            } catch (_: Exception) {
                return -1
            } finally {
                conn?.disconnect()
            }
        }
        return -1
    }

    val headCode = requestCode("HEAD", useRange = false)
    if (headCode in 200..299) return true
    if (headCode == 405 || headCode == 403 || headCode == 501) {
        val getCode = requestCode("GET", useRange = true)
        return getCode in 200..299
    }
    return false
}

fun resolveTesseractCoord(explicit: String?, isOffline: Boolean): String {
    val cleanExplicit = explicit?.trim()
    if (!cleanExplicit.isNullOrEmpty()) return cleanExplicit

    val fallback = "com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.7.0"
    if (isOffline) return fallback

    val candidates = listOf(
        "cz.adaptech.tesseract4android:tesseract4android:4.7.0" to
            "https://jitpack.io/cz/adaptech/tesseract4android/tesseract4android/4.7.0/tesseract4android-4.7.0.pom",
        "com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.7.0" to
            "https://jitpack.io/com/github/adaptech-cz/Tesseract4Android/tesseract4android/4.7.0/tesseract4android-4.7.0.pom",
        "com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.6.0" to
            "https://jitpack.io/com/github/adaptech-cz/Tesseract4Android/tesseract4android/4.6.0/tesseract4android-4.6.0.pom",
        "cz.adaptech.tesseract4android:tesseract4android:4.6.0" to
            "https://jitpack.io/cz/adaptech/tesseract4android/tesseract4android/4.6.0/tesseract4android-4.6.0.pom",
        "com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.5.0" to
            "https://jitpack.io/com/github/adaptech-cz/Tesseract4Android/tesseract4android/4.5.0/tesseract4android-4.5.0.pom",
        "cz.adaptech.tesseract4android:tesseract4android:4.8.0" to
            "https://repo.maven.apache.org/maven2/cz/adaptech/tesseract4android/tesseract4android/4.8.0/tesseract4android-4.8.0.pom",
        "com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.8.0" to
            "https://jitpack.io/com/github/adaptech-cz/Tesseract4Android/tesseract4android/4.8.0/tesseract4android-4.8.0.pom"
    )

    for ((coord, url) in candidates) {
        if (pomExists(url)) {
            println("Resolved Tesseract4Android dependency: $coord")
            return coord
        }
    }
    println("Using default Tesseract4Android dependency: $fallback")
    return fallback
}

val tesseractDependency = resolveTesseractCoord(
    explicit = providers.gradleProperty("tesseractCoord").orNull,
    isOffline = gradle.startParameter.isOffline
)

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")

    // ML Kit OCR (lotynu, japonu, kinu, korejieciu, devanagari rasmenys)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")

    // Tesseract OCR (kirilica: rusu, ukrainieciu, baltarusiu, bulgaru, makedonu + graiku, arabu, hebraju, taju ir kt.)
    implementation(tesseractDependency)

    // ML Kit automatinis kalbos atpazinimas ir vertimas
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:translate:17.0.3")
}
