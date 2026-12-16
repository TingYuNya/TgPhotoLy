import java.net.URL
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.GZIPInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 内置代理核心 mihomo（Clash Verge 同款，GPL-3.0，源码见 https://github.com/MetaCubeX/mihomo/tree/v1.19.35）。
// 构建时从官方发布下载固定版本，核对 SHA-256 后放入原生库目录；不把二进制提交进仓库。
// 无法联网构建时，可设置环境变量 TGPHOTOLY_MIHOMO_GZ 指向已下载的同一文件，仍会核对校验值。
val mihomoVersion = "v1.19.35"
val mihomoAsset = "mihomo-android-arm64-v8-$mihomoVersion.gz"
val mihomoSha256 = "e4392f29e9f9858772570c5bac5e5e21d64e8cd7794759c2fdffad17a3201824"
val mihomoJniDir = layout.buildDirectory.dir("generated/mihomo/jniLibs")
val mihomoCache = rootProject.layout.projectDirectory.file(".gradle/mihomo/$mihomoAsset")
val mihomoLocal = providers.environmentVariable("TGPHOTOLY_MIHOMO_GZ")

val fetchMihomo by tasks.registering {
    val target = mihomoJniDir.map { it.file("arm64-v8a/libmihomo.so") }
    inputs.property("sha256", mihomoSha256)
    outputs.file(target)
    doLast {
        fun sha256(file: File): String = MessageDigest.getInstance("SHA-256").let { digest ->
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        val archive = mihomoLocal.orNull?.let(::File) ?: mihomoCache.asFile
        if (!archive.isFile || sha256(archive) != mihomoSha256) {
            check(mihomoLocal.orNull == null) { "TGPHOTOLY_MIHOMO_GZ 指向的文件校验值不符" }
            archive.parentFile.mkdirs()
            val url = "https://github.com/MetaCubeX/mihomo/releases/download/$mihomoVersion/$mihomoAsset"
            val partial = File(archive.path + ".part")
            val connection = URL(url).openConnection().apply {
                connectTimeout = 15_000
                readTimeout = 60_000
            }
            connection.getInputStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
            check(sha256(partial) == mihomoSha256) {
                partial.delete()
                "下载的 mihomo 校验值不符，已中止构建"
            }
            check(partial.renameTo(archive)) { "无法保存 mihomo 下载缓存" }
        }
        val output = target.get().asFile
        output.parentFile.mkdirs()
        GZIPInputStream(archive.inputStream()).use { input -> output.outputStream().use { input.copyTo(it) } }
    }
}
// 预览版和正式版都使用仓库根目录的许可证原文，避免维护多份副本。
val licenseAssets = layout.buildDirectory.dir("generated/projectLicense/assets")
val copyProjectLicense by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.file("LICENSE")) { into("licenses") }
    into(licenseAssets)
}
tasks.named("preBuild") { dependsOn(fetchMihomo, copyProjectLicense) }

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
        versionCode = 26121501
        versionName = "26.12.15"
        resourceConfigurations += listOf("zh", "zh-rCN", "en")
    }
    // 录音机读取服务通过 AIDL 与 Shizuku 进程通信。
    buildFeatures {
        aidl = true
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
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

    // 内置代理核心以原生库形式解压到安装目录，系统只允许从这里执行程序。
    sourceSets["main"].jniLibs.srcDir(mihomoJniDir)
    sourceSets["main"].assets.srcDir(licenseAssets)
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/*.version",
                "/META-INF/*.kotlin_module",
                "/kotlin/**/*.kotlin_builtins",
                "/kotlin-tooling-metadata.json",
                "/DebugProbesKt.bin",
                "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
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
    // 超限视频压缩。AndroidX Media3 采用 Apache-2.0。
    implementation("androidx.media3:media3-transformer:1.4.1")
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")
    // 读取录音机锁定录音（需用户自行安装并启动 Shizuku），MIT。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // 内置代理扫码导入，Apache-2.0。相机只在点「扫描二维码」时使用；相册识别不需要相机。
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
