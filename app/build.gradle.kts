import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The embedded WDTT engine is v22; its server migration logic needs a code of at least 22.
val appVersionName = "2.0.1"
val appVersionCode = 20001

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localProperties.load(localPropertiesFile.inputStream())
}

fun buildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val wdttPlusDomain = localProperties.getProperty("WDTT_PLUS_DOMAIN")
    ?.trim()
    ?.trimEnd('/')
    ?.takeIf { it.isNotBlank() }
    ?: "panksvpn.invalid" // upstream cloud features are off
val remoteActionPreview = providers.gradleProperty("REMOTE_ACTION_PREVIEW")
    .orNull
    ?.toBooleanStrictOrNull()
    ?: false
val releaseKeystoreProperty = localProperties.getProperty("KEYSTORE_FILE")
    ?.trim()
    .orEmpty()
val releaseKeystoreFile = when {
    releaseKeystoreProperty.startsWith("..") ->
        rootDir.resolve(releaseKeystoreProperty.removePrefix("../"))
    releaseKeystoreProperty.isNotBlank() -> file(releaseKeystoreProperty)
    else -> null
}
val releaseCredentialsComplete =
    listOf("KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD")
        .all { !localProperties.getProperty(it).isNullOrBlank() }
val localClientModeProperties = Properties()
val localClientModeFile = rootProject.file(".codex-local/android-build/client-mode.properties")
if (localClientModeFile.isFile) {
    localClientModeProperties.load(localClientModeFile.inputStream())
}
val localDiagnostics = localClientModeProperties.getProperty("diagnostics")
    ?.trim()?.toBooleanStrictOrNull() ?: false
// High-volume per-path measurements are opt-in even in local diagnostic builds.
val transportDiagnostics = localDiagnostics && providers.gradleProperty("TRANSPORT_METRICS")
    .map { it.toBooleanStrict() }.getOrElse(false)

android {
    namespace = "com.wdtt.plus"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wdtt.plus"
        minSdk = 28
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "MOD_RELEASE_DATE", "\"06.12.2026\"")
        buildConfigField("boolean", "TRANSPORT_DIAGNOSTICS", transportDiagnostics.toString())
        buildConfigField("String", "WDTT_PLUS_DOMAIN", buildConfigString(wdttPlusDomain))
        manifestPlaceholders["wdttPlusDomain"] = wdttPlusDomain
        
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            if (releaseKeystoreFile?.isFile == true) {
                storeFile = releaseKeystoreFile
                storePassword = localProperties.getProperty("KEYSTORE_PASSWORD")
                keyAlias = localProperties.getProperty("KEY_ALIAS")
                keyPassword = localProperties.getProperty("KEY_PASSWORD")
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    flavorDimensions += "role"
    productFlavors {
        create("client") {
            dimension = "role"
            applicationId = "com.panksvpn.client"
            buildConfigField("String", "HOME_ACTIVITY", "\"com.panksvpn.client.ClientActivity\"")
            manifestPlaceholders["appLabel"] = "PanksVPN"
            resValue("string", "app_package", "com.panksvpn.client")
        }
        create("admin") {
            dimension = "role"
            applicationId = "com.panksvpn.admin"
            buildConfigField("String", "HOME_ACTIVITY", "\"com.panksvpn.admin.AdminActivity\"")
            manifestPlaceholders["appLabel"] = "PanksVPN Admin"
            resValue("string", "app_package", "com.panksvpn.admin")
        }
    }

    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "REMOTE_ACTION_PREVIEW", "false")
        }
        getByName("release") {
            buildConfigField("boolean", "REMOTE_ACTION_PREVIEW", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without the owner's key the build falls back to the debug key, so it still installs for tests.
            signingConfig = signingConfigs.getByName(
                if (releaseKeystoreFile?.isFile == true && releaseCredentialsComplete) "release" else "debug"
            )
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
            excludes += "/META-INF/DEPENDENCIES"
            // Post-quantum test vectors of Bouncy Castle: SSH never uses them.
            excludes += "/org/bouncycastle/pqc/**"
        }
    }

    androidResources {
        // The Xray library brings its own geoip.dat and geosite.dat (27 MB); the client downloads the server's files instead.
        ignoreAssetsPatterns += listOf("!.svn", "!.git", "!.ds_store", "!*.scc", ".*", "!CVS", "!thumbs.db", "!picasa.ini", "!*~", "!geoip.dat", "!geosite.dat")
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            jniLibs.setSrcDirs(listOf("src/main/jniLibs"))
        }
        val privateAdapterTests = rootProject.file(".codex-local/android-vk-release-tests")
        if (privateAdapterTests.isDirectory) {
            getByName("test") { kotlin.directories.add(privateAdapterTests.absolutePath) }
        }
    }
}

val goClientDir = rootProject.layout.projectDirectory.dir("go_client")
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")
// Only the admin app installs servers, so only it carries the WDTT server.
val serverAssetFile = layout.projectDirectory.file("src/admin/assets/server")
val androidSdkDir = localProperties.getProperty("sdk.dir")
    ?: System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")

tasks.register<Exec>("buildNativeClient") {
    group = "build"
    description = "Builds Android libclient.so binaries from go_client sources."

    inputs.files(fileTree(goClientDir.asFile) {
        include("**/*.go", "go.mod", "go.sum")
    })
    inputs.files(fileTree(rootProject.file("pathprobe")) { include("**/*.go", "go.mod") })
    outputs.files(
        listOf("arm64-v8a", "armeabi-v7a", "x86_64").map { abi ->
            jniLibsDir.file("$abi/libclient.so")
        }
    )

    commandLine(
        "bash",
        "-lc",
        """
            set -euo pipefail
            sdk_dir="${'$'}1"
            go_dir="${'$'}2"
            jni_dir="${'$'}3"
            if [ -z "${'$'}sdk_dir" ]; then
                echo "Android SDK not found. Set sdk.dir in local.properties or ANDROID_HOME." >&2
                exit 1
            fi
            ndk_bin="$(ls -d "${'$'}sdk_dir"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64/bin 2>/dev/null | sort -V | tail -n 1)"
            if [ -z "${'$'}ndk_bin" ]; then
                echo "Android NDK not found under ${'$'}sdk_dir/ndk." >&2
                exit 1
            fi
            build_one() {
                abi="${'$'}1"
                goarch="${'$'}2"
                cc="${'$'}3"
                goarm="${'$'}4"
                mkdir -p "${'$'}jni_dir/${'$'}abi"
                if [ -n "${'$'}goarm" ]; then
                    env GOOS=android GOARCH="${'$'}goarch" GOARM="${'$'}goarm" CGO_ENABLED=1 CC="${'$'}ndk_bin/${'$'}cc" \
                        go build -buildvcs=false -trimpath \
                        -ldflags="-s -w -checklinkname=0 -linkmode=external -extldflags=-Wl,-z,max-page-size=16384" \
                        -buildmode=pie \
                        -o "${'$'}jni_dir/${'$'}abi/libclient.so" .
                else
                    env GOOS=android GOARCH="${'$'}goarch" CGO_ENABLED=1 CC="${'$'}ndk_bin/${'$'}cc" \
                        go build -buildvcs=false -trimpath \
                        -ldflags="-s -w -checklinkname=0 -linkmode=external -extldflags=-Wl,-z,max-page-size=16384" \
                        -buildmode=pie \
                        -o "${'$'}jni_dir/${'$'}abi/libclient.so" .
                fi
            }
            cd "${'$'}go_dir"
            build_one arm64-v8a arm64 aarch64-linux-android29-clang ""
            build_one armeabi-v7a arm armv7a-linux-androideabi29-clang 7
            build_one x86_64 amd64 x86_64-linux-android29-clang ""
        """.trimIndent(),
        "bash",
        androidSdkDir.orEmpty(),
        goClientDir.asFile.absolutePath,
        jniLibsDir.asFile.absolutePath
    )
}

tasks.matching {
    it.name.startsWith("merge") &&
        (it.name.endsWith("NativeLibs") || it.name.endsWith("JniLibFolders"))
}.configureEach {
    dependsOn("buildNativeClient")
}

tasks.register<Exec>("buildServerAsset") {
    group = "build"
    description = "Builds the Linux wdtt-server binary embedded into Android deploy assets."
    workingDir(rootProject.layout.projectDirectory.asFile)

    inputs.files(fileTree(rootProject.layout.projectDirectory.asFile) {
        include("*.go", "go.mod", "go.sum")
        exclude("build/**", "app/**", "go_client/**")
    })
    inputs.files(fileTree(rootProject.file("pathprobe")) { include("**/*.go", "go.mod") })
    outputs.file(serverAssetFile)

    commandLine(
        "bash",
        "-lc",
        """
            set -euo pipefail
            out="${'$'}1"
            mkdir -p "$(dirname "${'$'}out")"
            env GOOS=linux GOARCH=amd64 CGO_ENABLED=0 \
                go build -buildvcs=false -trimpath -ldflags="-s -w" -o "${'$'}out" .
        """.trimIndent(),
        "bash",
        serverAssetFile.asFile.absolutePath
    )
}

tasks.matching {
    it.name.startsWith("merge") && it.name.endsWith("Assets")
}.configureEach {
    dependsOn("buildServerAsset")
}

// Native artifacts remain ordered only, so ordinary source-only lint does not
// build them. The standalone installer is intentionally never an Android asset.
tasks.matching { it.name.contains("Lint", ignoreCase = true) }.configureEach {
    mustRunAfter("buildServerAsset", "buildNativeClient")
}

// The admin app never opens a tunnel: the WDTT client and WireGuard libraries would only take space.
androidComponents {
    onVariants(selector().withFlavor("role" to "admin")) { variant ->
        variant.packaging.jniLibs.excludes.addAll(listOf("**/libclient.so", "**/libwg-go.so"))
    }
}

dependencies {
    // Xray core for the client only. scripts/fetch-xray.sh downloads and verifies it.
    "clientImplementation"(files("libs/libv2ray.aar"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.webkit:webkit:1.13.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    implementation("com.github.mwiede:jsch:2.28.7")
    implementation("org.bouncycastle:bcprov-jdk18on:1.85.2")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")
    "adminImplementation"("androidx.biometric:biometric:1.1.0")
    "adminImplementation"("androidx.fragment:fragment-ktx:1.8.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260522")
}
