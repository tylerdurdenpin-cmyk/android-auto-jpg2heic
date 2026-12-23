plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.lxp.photocompressor"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lxp.photocompressor"
        minSdk = 35
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
        }
    }

    signingConfigs {
        create("release") {
            // Keystore НЕ хранится в репозитории. Если не заданы переменные
            // окружения, используется локальный app/release.keystore (в .gitignore).
            //   export RELEASE_STORE_FILE=/path/to/keystore.jks
            //   export RELEASE_STORE_PASSWORD=...
            //   export RELEASE_KEY_ALIAS=...
            //   export RELEASE_KEY_PASSWORD=...
            val localKeystore = file("release.keystore")
            storeFile = System.getenv("RELEASE_STORE_FILE")?.let { file(it) } ?: localKeystore.takeIf { it.exists() }
            storePassword = System.getenv("RELEASE_STORE_PASSWORD") ?: "photocompressor"
            keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: "photocompressor"
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD") ?: "photocompressor"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // KT-73255: DI-аннотации (@ApplicationContext и т.п.) должны применяться
    // и к value-параметру, и к полю (иначе warning в Kotlin 2.2+)
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            freeCompilerArgs.add("-Xannotation-default-target=param-property")
        }
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.navigation.compose)
    debugImplementation(libs.androidx.ui.tooling)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)

    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.heifwriter)
    implementation(libs.androidx.datastore.preferences)

    testImplementation(libs.junit)
}