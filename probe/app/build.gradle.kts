plugins { id("com.android.application") }

android {
    namespace = "io.github.ikutakanpani.netplayer.probe"
    compileSdk = 36
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "io.github.ikutakanpani.netplayer.probe"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        externalNativeBuild {
            // 16KB ページの整列でリンクする（仕様書 3.3 節）
            cmake { arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" }
        }
    }
    externalNativeBuild {
        // Media3 の FFmpeg の音声デコーダ（DTS 用）。FFmpeg は ../ffmpeg-ext/jni/build_ffmpeg_arm.sh で先に作っておく
        cmake {
            path = file("../../ffmpeg-ext/jni/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        resources {
            excludes += setOf("META-INF/versions/**", "META-INF/*.MF", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("org.codelibs:jcifs:3.0.6")
    compileOnly("androidx.annotation:annotation:1.9.1")
    compileOnly("org.checkerframework:checker-qual:3.42.0")
    implementation("org.slf4j:slf4j-nop:2.0.17")
}
