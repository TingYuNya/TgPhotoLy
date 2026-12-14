import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingDir = providers.environmentVariable("TGPHOTOLY_SIGNING_DIR")
    .orNull?.let { rootProject.file(it) }
val signingProperties = signingDir?.resolve("signing.properties")?.let { config ->
    require(config.isFile) { "本机签名目录缺少 signing.properties" }
    Properties().apply { config.inputStream().use { load(it) } }
}

android {
    namespace = "com.local.tgphotosync"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.local.tgphotosync"
        minSdk = 26
        targetSdk = 34
        testInstrumentationRunner = "com.local.tgphotosync.SyncRecoveryInstrumentation"
        versionCode = 26121405
        versionName = "26.12.14"
    }

    val localSigning = signingProperties?.let { config ->
        signingConfigs.create("localRelease") {
            val dir = requireNotNull(signingDir)
            // signing.properties 可用 storeFile 指定证书文件名；未指定时使用目录里唯一的 .p12 文件。
            storeFile = config.getProperty("storeFile")?.let(dir::resolve)
                ?: dir.listFiles { f -> f.extension == "p12" }.orEmpty().singleOrNull()
                ?: error("签名目录里应有且只有一个 .p12 文件，或在 signing.properties 中填写 storeFile")
            storeType = "PKCS12"
            storePassword = config.getProperty("storePassword")
            keyAlias = config.getProperty("keyAlias")
            keyPassword = config.getProperty("keyPassword")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".preview"
            versionNameSuffix = "-preview.1"
        }
        release {
            isMinifyEnabled = false
            if (localSigning != null) signingConfig = localSigning
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

tasks.matching { it.name in setOf("packageRelease", "packageReleaseBundle") }.configureEach {
    doFirst {
        check(signingProperties != null) { "请先设置 TGPHOTOLY_SIGNING_DIR 指向本机签名目录" }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.startup:startup-runtime:1.1.1")
}
