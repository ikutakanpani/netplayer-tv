import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// リリース版の署名に使う鍵の設定。リポジトリに入れないファイル（最上位の private/keystore.properties）から読む。
// 鍵束もパスワードも、このファイルやリポジトリには書かない。設定のファイルがなければ、リリース版は署名なしでできる。
// 設定のファイルに書くもの:
//   storeFile=鍵束の場所（private/ から見た相対パスか、絶対パス）
//   storePassword=鍵束のパスワード
//   keyAlias=鍵の別名
//   keyPassword=鍵のパスワード
val keystorePropertiesFile = file("../../private/keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) keystorePropertiesFile.inputStream().use { load(it) }
}

fun keystoreValue(name: String): String =
    keystoreProperties.getProperty(name)?.takeIf { it.isNotBlank() }
        ?: error("private/keystore.properties に $name がない")

android {
    namespace = "io.github.ikutakanpani.netplayer"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "io.github.ikutakanpani.netplayer"
        minSdk = 28
        targetSdk = 36
        versionCode = 11
        versionName = "0.2.8"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        externalNativeBuild {
            // 16KB ページの整列でリンクする（仕様書 3.3 節）
            cmake { arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" }
        }
    }
    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        // Media3 の FFmpeg の音声デコーダ（DTS 用）。FFmpeg 本体は ../ffmpeg-ext/jni/build_ffmpeg_arm.sh で先に作っておく
        cmake {
            path = file("../../ffmpeg-ext/jni/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    signingConfigs {
        if (keystorePropertiesFile.isFile) {
            create("release") {
                storeFile = keystorePropertiesFile.parentFile.resolve(keystoreValue("storeFile"))
                storePassword = keystoreValue("storePassword")
                keyAlias = keystoreValue("keyAlias")
                keyPassword = keystoreValue("keyPassword")
            }
        }
    }
    buildTypes {
        // 配る APK はリリース版にする（デバッグ版と違い、debuggable が付かない。既定のままで false）
        getByName("release") {
            // 縮小・難読化（R8）はかけない（仕様書 3.4 節）。かけると、名前で引かれるクラスが消えたり名前が変わったりして、
            // 実行時に動かなくなるおそれがある:
            //  - FFmpeg の拡張: JNI の側が、クラスとメソッドを名前の文字列で探す（ffmpeg_jni.cc の FindClass、GetMethodID）。
            //    Media3 も、FfmpegAudioRenderer をクラスの名前で読み込む（仕様書 7.5 節）
            //  - jcifs: クラスを名前で読み込む所がある。暗号の部品（Bouncy Castle）も、名前の文字列から読み込まれる（仕様書 8.2 節）
            // かけるなら、保つ規則を書いて、SMB の接続と DTS の再生を実機で確かめてからにする
            isMinifyEnabled = false
            // 鍵の設定がなければ null のままで、署名なしの APK ができる（ビルドは通る）
            signingConfig = signingConfigs.findByName("release")
        }
    }
    packaging {
        resources {
            // 部品のライセンスの文（META-INF/LICENSE*、META-INF/NOTICE*）は、ここでは外さない。
            // いまの依存で、外さないことで APK に入るのは Bouncy Castle の META-INF/LICENSE.md の 1 つだけで、同じ名前の重なりは起きない。
            // META-INF/LICENSE、LICENSE.txt、NOTICE、NOTICE.txt は、Android Gradle Plugin の既定で外れる
            // （SLF4J の LICENSE.txt は slf4j-api と slf4j-nop の両方にあるが、このため重ならない）。
            // 画面で読むライセンスの全文は、src/main/assets/licenses/ に入れてある（最上位の licenses/ と同じ中身）。
            // 依存を足して、同じ名前の重なりでビルドが止まったときは、中身を見てから pickFirsts か merges に足す
            excludes += setOf("META-INF/versions/**", "META-INF/*.MF", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST", "META-INF/DEPENDENCIES")
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.tv:tv-material:1.1.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.2")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.codelibs:jcifs:3.0.6")
    implementation("org.slf4j:slf4j-nop:2.0.17")
    compileOnly("androidx.annotation:annotation:1.9.1")
    compileOnly("org.checkerframework:checker-qual:3.42.0")
}
