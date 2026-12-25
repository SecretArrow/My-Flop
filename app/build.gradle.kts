plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

import java.io.File

android {
    namespace = "com.flop.airdrop"
    compileSdk = 35

    val ksPath = System.getenv("FLOP_KEYSTORE") ?: "../keystore/flop-release.jks"
    val ksExists = rootProject.file(ksPath).let { try { file(it).exists() } catch (e: Exception) { false } }
    val storePw = System.getenv("FLOP_KEYSTORE_PASSWORD") ?: "flopandroid"
    val keyAliasVal = System.getenv("FLOP_KEY_ALIAS") ?: "flop"
    val keyPw = System.getenv("FLOP_KEY_PASSWORD") ?: "flopandroid"

    // v1.19.2: VARIAN LITE — build tanpa fitur root/su (`gradle -PFLOP_LITE=true`).
    // Perbedaan vs full:
    //  - applicationId "com.flop.airdrop.lite" → bisa terpasang BERDAMPINGAN
    //    dengan versi full (data/DataStore terpisah karena beda appId).
    //  - BuildConfig.ROOT_VARIANT = true → RootShellTransport tidak pernah
    //    mengeksekusi `su` (probe selalu false); UI root (chip "Root (su)",
    //    section Root di Diagnostics) disembunyikan.
    //  - Label launcher "My Flop Lite" (manifestPlaceholder) + versionName
    //    berakhiran "-lite".
    //  - Build directory terpisah (app/build-lite) agar artifact full & lite
    //    tidak saling menimpa saat keduanya dibangun di CI yang sama.
    val lite = (project.findProperty("FLOP_LITE") as? String)?.toBooleanStrictOrNull() ?: false

    if (lite) {
        project.buildDir = File(rootProject.projectDir, "app/build-lite")
    }

    defaultConfig {
        applicationId = if (lite) "com.flop.airdrop.lite" else "com.flop.airdrop"
        minSdk = 26
        targetSdk = 35
        versionCode = 39
        versionName = if (lite) "1.22.0-lite" else "1.22.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // FLOP_AUTO_MINER_SPEND (default true): automatic miner monitoring &
        // spending aktif tanpa perlu konfigurasi; env menimpa saat build.
        buildConfigField("boolean", "AUTO_MINER_SPEND", System.getenv("FLOP_AUTO_MINER_SPEND") ?: "true")
        // v1.19.2: true → varian lite (fitur root/su dinonaktifkan penuh).
        buildConfigField("boolean", "ROOT_VARIANT", lite.toString())

        // v1.19.2: label launcher via placeholder — "My Flop Lite" di varian
        // lite, "My Flop" di full (manifest android:label="${appLabel}").
        manifestPlaceholders["appLabel"] = if (lite) "My Flop Lite" else "My Flop"
    }

    signingConfigs {
        create("release") {
            if (ksExists) {
                storeFile = file(ksPath)
                storePassword = storePw
                keyAlias = keyAliasVal
                keyPassword = keyPw
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (ksExists) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    // v1.21: NAMA FILE APK MEMUAT VERSI — API resmi AGP (outputFileName),
    // bekerja lintas versi Gradle (setProperty("archivesBaseName") ditolak
    // Gradle 9). Hasil:
    //   My-Flop-v1.21.0-arm64-v8a-release.apk        (full)
    //   My-Flop-Lite-v1.21.0-arm64-v8a-release.apk   (lite)
    // (dulu "app-arm64-v8a-release-unsigned.apk" — versi tidak terlihat
    //  sampai APK dibuka installer; sekarang jelas sejak unduhan.)
    applicationVariants.all {
        outputs.all {
            val out = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            val abi = out.filters.firstOrNull()?.identifier ?: "universal"
            // Nama file memakai versi TANPA suffix "-lite" (suffix versionName
            // hanya utk badging dalam APK) supaya tidak dobel: nama sudah
            // diawali "My-Flop-Lite-".
            val fileVersion = if (lite) versionName.removeSuffix("-lite") else versionName
            val prefix = if (lite) "My-Flop-Lite" else "My-Flop"
            out.outputFileName = "${prefix}-v$fileVersion-$abi-release.apk"
            true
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
        buildConfig = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs.useLegacyPackaging = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Crypto
    implementation("dev.sublab:sr25519-kotlin:1.0.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("cash.z.ecc.android:kotlin-bip39-jvm:1.0.9")
    implementation("dev.sublab:common-kotlin:1.0.0")
    implementation("dev.sublab:hashing-kotlin:1.0.0")
    implementation("dev.sublab:curve25519-kotlin:1.0.0")
    implementation("com.chrynan.krypt:krypt-csprng:0.2.1")

    // AndroidX core
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    // Compose
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // DataStore + WorkManager
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // Test
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("io.mockk:mockk:1.13.13")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlin:kotlin-test:2.0.21")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
