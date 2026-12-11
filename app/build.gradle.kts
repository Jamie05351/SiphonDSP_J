import org.gradle.api.plugins.BasePluginExtension
import java.util.Properties

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use(::load)
    }
}

plugins {
    id("com.android.application")
    id("com.google.devtools.ksp") version AndroidConfig.kspVersion
    id("dev.rikka.tools.refine") version AndroidConfig.rikkaRefineVersion
    id("org.jetbrains.kotlin.plugin.serialization") version AndroidConfig.kotlinVersion
    id("org.jetbrains.kotlin.plugin.compose") version AndroidConfig.kotlinVersion
}

android {

    // The head unit is arm64. CI's Baseline Profile job runs an x86_64 emulator and adds that ABI
    // with -Psiphon.extraAbis=x86_64 (the engine has a scalar path for non-arm64).
    val SUPPORTED_ABIS = setOf("arm64-v8a") +
        (findProperty("siphon.extraAbis") as String?).orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
    // CI passes its run number as -PsiphonCiBuild=N: versionCode 100000 + N, versionName
    // "<base>-build.N". Passed as a property rather than written into buildSrc, which made
    // Gradle recompile the build scripts and miss its build cache on every run.
    val ciBuild = (findProperty("siphonCiBuild") as String?)?.trim()?.takeIf(String::isNotEmpty)?.toInt()
    val appVersionCode = ciBuild?.let { 100000 + it } ?: AndroidConfig.versionCode
    val appVersionName = ciBuild?.let { "${AndroidConfig.versionName}-build.$it" } ?: AndroidConfig.versionName
    compileSdk = AndroidConfig.compileSdk
    project.extensions.configure<BasePluginExtension>("base") {
        archivesName.set("SiphonDSP-v$appVersionName")
    }

    // English only: also keeps the libraries' own translations (AppCompat, Material, Compose)
    // out of the APK.
    androidResources {
        localeFilters += "en"
    }

    defaultConfig {
        applicationId = "app.siphondsp"
        minSdk = AndroidConfig.minSdk
        targetSdk = AndroidConfig.targetSdk
        versionCode = appVersionCode
        versionName = appVersionName

        manifestPlaceholders["label"] = "J_DSP"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "COMMIT_COUNT", "\"${getCommitCount()}\"")
        buildConfigField("String", "COMMIT_SHA", "\"${getGitSha()}\"")
        buildConfigField("String", "BUILD_TIME", "\"${getBuildTime()}\"")
        buildConfigField("boolean", "PREVIEW", "false")
        buildConfigField("boolean", "PLUGIN", "false")
        // Formerly the rootless/full flavor pair -- the only combination that ever shipped, now
        // the sole configuration. isRootless()/isRoot()/isPlugin() still read these constants.
        buildConfigField("boolean", "ROOTLESS", "true")
        buildConfigField("boolean", "FOSS_ONLY", "false")

        externalNativeBuild {
            cmake {
                arguments.addAll(listOf("-DANDROID_ARM_NEON=ON"))
            }
        }
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-${getCommitCount()}"
        }
        getByName("release") {
            // R8 + resource shrinking: drops unused code and any res/ file nothing references.
            // Keep rules for JNI, name-based lookups and Gson models live in proguard-rules.pro
            // and res/raw/keep.xml.
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        create("preview") {
            initWith(getByName("release"))
            buildConfigField("boolean", "PREVIEW", "true")

            val debugType = getByName("debug")
            versionNameSuffix = debugType.versionNameSuffix
            matchingFallbacks.add("release")
        }
        // What :baselineprofile drives to generate src/main/baseline-prof.txt: release, but not
        // shrunk, so the profile names the classes and methods as they are in the source (R8
        // rewrites the profile when it shrinks a real release). Profileable via the manifest.
        create("benchmark") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks.add("release")
        }
    }

    // Product flavors removed: only the rootless x full combination ever shipped. The other
    // `version` modes (root, plugin) and the FOSS `fdroid` build are gone; their flavor source
    // sets folded into src/main (RootShellImpl/UpdateManager from rootless). Firebase
    // (Crashlytics/Analytics) is removed too: this is a private build nobody collected reports
    // for. See buildConfigField ROOTLESS/FOSS_ONLY/PLUGIN in defaultConfig above.

    sourceSets {
        // Use different app icon for non-release builds
        getByName("debug").res.directories.add("src/debug/res")
    }

    // Export multiple CPU architecture split apks
    splits {
        abi {
            isEnable = true
            reset()
            include(*SUPPORTED_ABIS.toTypedArray())
            isUniversalApk = false
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
        disable += setOf("ObsoleteSdkInt")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
        // Disable unused features
        aidl = false
        shaders = false
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    namespace = "app.siphondsp"
}

// AGP 9 only creates unit-test tasks for the tested build type (debug). CI runs the shared
// JVM/Robolectric suite against Preview, the variant it packages and ships, whose Pluto no-op
// libraries and missing LeakCanary keep debug-only dependencies off that path:
// :app:testPreviewUnitTest.
androidComponents {
    beforeVariants(selector().withBuildType("preview")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}

composeCompiler {
    // Metrics/reports left off by default; enable if you need to diagnose recomposition
    // or stability issues on the head-unit target (Snapdragon 662).
}

dependencies {
    // Kotlin extensions
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    // AndroidX
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    // Applies src/main/baseline-prof.txt on installs that don't come from Play (the head unit).
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.mediarouter:mediarouter:1.8.1")

    // Material
    implementation("com.google.android.material:material:1.14.0")

    // Jetpack Compose
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    // Dependency injection
    implementation("io.insert-koin:koin-android:4.2.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")

    // Logging
    implementation("com.jakewharton.timber:timber:5.0.1")
    implementation("com.github.bastienpaulfr:Treessence:1.1.2")

    // IO
    implementation("org.kamranzafar:jtar:2.3")
    implementation("com.squareup.okio:okio:3.17.0")

    // Room databases
    val roomVersion = "2.8.4"
    implementation("androidx.room:room-runtime:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")
    implementation("androidx.room:room-ktx:${roomVersion}")

    // Shizuku
    implementation("dev.rikka.shizuku:api:${AndroidConfig.shizukuVersion}")
    implementation("dev.rikka.shizuku:provider:${AndroidConfig.shizukuVersion}")

    // Used for backup file access
    implementation("com.github.tachiyomiorg:unifile:17bec43")

    // Hidden APIs
    implementation("dev.rikka.tools.refine:runtime:${AndroidConfig.rikkaRefineVersion}")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    compileOnly(project(":hidden-api-refined"))
    implementation(project(":hidden-api-impl"))

    // Debug utilities
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")
    debugImplementation("com.plutolib:pluto:2.2.2")
    "previewImplementation"("com.plutolib:pluto-no-op:2.2.2")
    releaseImplementation("com.plutolib:pluto-no-op:2.2.2")
    "benchmarkImplementation"("com.plutolib:pluto-no-op:2.2.2")
    debugImplementation("com.plutolib.plugins:bundle-core:2.2.2")
    "previewImplementation"("com.plutolib.plugins:bundle-core-no-op:2.2.2")
    releaseImplementation("com.plutolib.plugins:bundle-core-no-op:2.2.2")
    "benchmarkImplementation"("com.plutolib.plugins:bundle-core-no-op:2.2.2")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.14.2")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // Robolectric 4.16.1 transitively pulls conscrypt-openjdk-uber:2.5.2, whose signing
    // certificate has since expired with no trusted timestamp -- the JVM's class-load-time
    // jar verifier rejects it (SecurityException at ManifestEntryVerifier), even though it's
    // otherwise a valid jar. 2.6.1 ships unsigned entirely, so no verification is ever
    // triggered when Robolectric loads classes from it. Declared directly so Gradle's default
    // "highest version wins" conflict resolution picks it over Robolectric's transitive 2.5.2.
    testImplementation("org.conscrypt:conscrypt-openjdk-uber:2.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}

tasks.withType<Test>().configureEach {
    // Two test JVMs: CI runners have 4 cores and the Robolectric suite is CPU-bound.
    maxParallelForks = 2
    jvmArgs("-Djava.security.properties=${projectDir}/robolectric-test.security")
}
