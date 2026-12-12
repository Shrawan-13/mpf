plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.mpf.host"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.mpf.host"
        // Overwritten by the mpf CLI from the project's mpf.toml at build time.
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        // Step 1: single ABI. x86_64 (emulator) joins before first public release.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                // Injected by the mpf CLI: prebuilt libluajit.a per ABI +
                // the LuaJIT headers dir. See cpp/CMakeLists.txt.
                val luajitLib = providers.gradleProperty("mpfLuajitLib").orNull ?: ""
                val luajitSrc = providers.gradleProperty("mpfLuajitSrc").orNull ?: ""
                arguments += listOf(
                    "-DMPF_LUAJIT_LIB=$luajitLib",
                    "-DMPF_LUAJIT_SRC=$luajitSrc",
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

dependencies {
    // Yoga layout engine (flexbox) used by the UiHost view group.
    // Vendored AARs (com.facebook.yoga:yoga:3.2.1 + its runtime dep
    // com.facebook.soloader:soloader:0.10.5, which loads libyoga.so) so
    // builds never depend on Maven Central for them. Local file deps
    // don't resolve POM transitives — that's why soloader is explicit:
    // without it YogaNative fails with NoClassDefFoundError (SoLoader).
    implementation(files("libs/yoga-3.2.1-debug.aar"))
    implementation(files("libs/soloader-0.10.5.aar"))
}
