// App module. NOTE: scaffold only — requires Android SDK 34 + NDK to build.
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing is read from keystore.properties (git-ignored, created
// on the build machine). Without it, release builds stay unsigned.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "net.anlr.app"
    compileSdk = 34
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "net.anlr.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../../native/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            // Extract bundled .so files (libproot.so & friends) into
            // nativeLibraryDir so they stay executable at runtime —
            // PRoot is launched as a native executable, not dlopen'ed.
            useLegacyPackaging = true
            // NEVER strip the bundled PRoot binaries: AGP's strip pass
            // shrinks libproot.so (329,697 -> 297,944 bytes) and the
            // stripped binary segfaults the moment it starts a guest
            // (proven on-device: exit 139 even for /bin/true, while the
            // unstripped binary works). PRoot depends on its ELF layout.
            keepDebugSymbols += listOf(
                "**/libproot.so",
                "**/libprootloader.so",
                "**/libtalloc.so",
                "**/libandroid-shmem.so"
            )
        }
    }

    signingConfigs {
        if (keystoreProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystoreProps.getProperty("storeFile") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
