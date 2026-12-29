import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
}

android {
    namespace = "online.qubiteapp.app"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "online.qubiteapp.app"
        // Android 10: оттуда начинаются RenderNode и быстрый слой пера.
        minSdk = 29
        targetSdk = 37
        versionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("versionName") as String?) ?: "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Телефонам и планшетам нужен arm64; эмулятору на GitHub — x86_64 (-Pabi=x86_64).
        ndk { abiFilters += ((findProperty("abi") as String?) ?: "arm64-v8a").split(",") }
    }

    signingConfigs {
        val store = System.getenv("QUBITE_KEYSTORE")
        if (store != null) create("release") {
            storeFile = rootProject.file(store)
            storePassword = System.getenv("QUBITE_KEY_PASSWORD")
            keyAlias = System.getenv("QUBITE_KEY_ALIAS")
            keyPassword = System.getenv("QUBITE_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    // Полная сборка читает уведомления планшета, обычная — нет (src/notices/AndroidManifest.xml).
    if (hasProperty("notices")) sourceSets.getByName("release").manifest.srcFile("src/notices/AndroidManifest.xml")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    // Обычные тесты идут без Android: журнал (Log) там молчит, а не падает.
    testOptions {
        unitTests.isReturnDefaultValues = true
        // В журнале проверки — что именно не сошлось, а не только номер строки.
        unitTests.all { it.testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }
    }
    // Весь интерфейс на русском: переводов нет намеренно.
    lint { disable += setOf("MissingTranslation", "SetTextI18n") }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.compose)
    implementation(libs.work)
    implementation(libs.webkit)
    implementation(libs.javascript.engine)
    implementation(libs.ink.authoring)
    implementation(libs.ink.brush)
    implementation(libs.ink.strokes)
    implementation(libs.ink.geometry)
    implementation(libs.ink.rendering)
    implementation(libs.coroutines)
    implementation(libs.okhttp)
    implementation(libs.mlkit.ink)
    testImplementation(libs.junit)
    // В обычных тестах org.json из Android — пустышка.
    testImplementation(libs.json)
    // Холст проверяется на эмуляторе: касания, щипки, плитки и скорость кадра.
    androidTestImplementation(libs.test.core)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
}
