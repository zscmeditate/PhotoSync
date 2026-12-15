import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// 版本号按「日期.当天第几次打包」生成，例如 20261124.001。
// 序号只在源码内容发生变化时递增：未改代码的重复构建/安装（如只推送设备）沿用当前版本号，不消耗编号。
val versionFile = rootProject.file("version.properties")
val buildDay = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
val storedVersion = Properties().apply {
    if (versionFile.exists()) versionFile.inputStream().use { load(it) }
}

// 源码指纹：app/src 与各构建脚本的内容哈希，用于判断代码是否真的变化
// 哈希前统一换行符（CRLF→LF），避免 git 检出导致的换行差异被误判成代码改动
fun normalizedBytes(file: File): ByteArray {
    val bytes = file.readBytes()
    val out = ByteArrayOutputStream(bytes.size)
    for (i in bytes.indices) {
        if (bytes[i] == 13.toByte() && i + 1 < bytes.size && bytes[i + 1] == 10.toByte()) continue
        out.write(bytes[i].toInt())
    }
    return out.toByteArray()
}

fun sourceFingerprint(): String {
    val files = buildList {
        addAll(project.file("src").walkTopDown().filter { it.isFile }.toList())
        listOf(
            project.file("build.gradle.kts"),
            rootProject.file("build.gradle.kts"),
            rootProject.file("settings.gradle.kts"),
            rootProject.file("gradle.properties"),
            rootProject.file("gradle/libs.versions.toml")
        ).filter { it.isFile }.forEach { add(it) }
    }.sortedBy { it.absolutePath }
    val digest = MessageDigest.getInstance("SHA-256")
    files.forEach { f ->
        digest.update(f.absolutePath.toByteArray())
        digest.update(normalizedBytes(f))
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val currentFingerprint = sourceFingerprint()
val storedCount = storedVersion.getProperty("count")?.toIntOrNull() ?: 0
val sameDay = storedVersion.getProperty("date") == buildDay
val codeUnchanged = sameDay && storedVersion.getProperty("fingerprint") == currentFingerprint
val buildSeq = when {
    codeUnchanged -> storedCount
    sameDay -> storedCount + 1
    else -> 1
}
val appVersionName = "$buildDay.${String.format(Locale.US, "%03d", buildSeq)}"

fun persistBuildVersion() {
    Properties().apply {
        setProperty("date", buildDay)
        setProperty("count", buildSeq.toString())
        setProperty("fingerprint", currentFingerprint)
    }.store(versionFile.outputStream(), null)
}

// 只在真正执行 APK/AAB 打包任务后写回编号；IDE 同步、单元测试、clean、只编译都不会消耗编号。
// 不能按任务图里是否含 assemble 判断：testDebugUnitTest 等也会拉入 assembleDebugUnitTest 而被误判。
tasks.configureEach {
    if (name.matches(Regex("^(package|bundle)(Debug|Release)$"))) {
        doLast { persistBuildVersion() }
    }
}

// key 与密码都不随仓库分发：从本机 C:/key 与 C:/pass.txt 读取，换电脑时手动拷贝这两个文件。
// pass.txt 首行即 keystore 密码（store 与 key 共用）。
val keystoreFile = file("C:/key")
val keystorePassword: String = run {
    val passFile = file("C:/pass.txt")
    if (!passFile.isFile) {
        throw GradleException("缺少签名密码：请把 keystore 密码写入 ${passFile.path} 的首行")
    }
    passFile.readLines().firstOrNull { it.isNotBlank() }?.trim()
        ?: throw GradleException("${passFile.path} 内容为空，请在第一行写入 keystore 密码")
}

android {
    namespace = "com.photosync.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.photosync.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = appVersionName
    }

    // 统一签名：debug 与 release 都用本机固定位置的 key（C:/key）签名，换电脑时手动把 key 与 pass.txt 拷到 C 盘根目录。
    signingConfigs {
        create("photosync") {
            storeFile = keystoreFile
            storePassword = keystorePassword
            keyAlias = project.findProperty("photosync.key.alias") as String? ?: "key"
            keyPassword = keystorePassword
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("photosync")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("photosync")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.4")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.jakewharton.retrofit:retrofit2-kotlinx-serialization-converter:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    testImplementation("junit:junit:4.13.2")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
