import java.io.File
import java.time.OffsetDateTime

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}
// Gradle tracks exec output and environment providers as configuration-cache inputs.
val repositoryRoot = rootProject.projectDir.resolve("../..")
val gitExecutable by lazy {
    providers.environmentVariable("PATH").orNull.orEmpty().split(File.pathSeparator)
        .map { File(it, if (System.getProperty("os.name").startsWith("Windows")) "git.exe" else "git") }
        .firstOrNull { it.isFile && it.canExecute() }
}
fun git(vararg args: String): String? {
    if (!repositoryRoot.resolve(".git").exists()) return null
    val executable = gitExecutable ?: return null
    val result = providers.exec {
        workingDir(repositoryRoot)
        commandLine(executable.absolutePath, *args)
        isIgnoreExitValue = true
    }
    return if (result.result.get().exitValue == 0) result.standardOutput.asText.get().trim() else null
}
fun identity(name: String): String? = providers.environmentVariable(name)
    .orElse(providers.gradleProperty(name)).orNull

val completeHistory by lazy { git("rev-parse", "--is-shallow-repository") == "false" }
val buildNumber = identity("WILDSTRING_BUILD_NUMBER")?.let {
    require(it.toIntOrNull() != null && it.toInt() > 0) { "Invalid WILDSTRING_BUILD_NUMBER" }
    it.toInt()
} ?: (if (completeHistory) git("rev-list", "--count", "HEAD")?.toIntOrNull() else null) ?: 70
val gitSha = (identity("WILDSTRING_COMMIT_SHA") ?: git("rev-parse", "HEAD")).orEmpty()
require(gitSha.isEmpty() || gitSha.matches(Regex("[a-fA-F0-9]{40}"))) { "Invalid WILDSTRING_COMMIT_SHA" }
val commitTime = (identity("WILDSTRING_COMMIT_TIME") ?: git("show", "-s", "--format=%cI", "HEAD"))
    ?.let { OffsetDateTime.parse(it).toInstant().toString() }.orEmpty()
val buildDirty = identity("WILDSTRING_DIRTY")?.let {
    require(it.lowercase() in setOf("true", "false", "1", "0")) { "Invalid WILDSTRING_DIRTY" }
    it == "1" || it.equals("true", ignoreCase = true)
} ?: (git("status", "--porcelain", "--", ".", ":(exclude).env*", ":(exclude)**/.env*")?.isNotEmpty() == true)
fun buildStringLiteral(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val robolectricSdk = configurations.create("robolectricSdk") {
    isCanBeConsumed = false
    isTransitive = false
}
val enableAbiSplits = providers.gradleProperty("wildstring.abiSplits")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)
val buildNativeReader = !providers.gradleProperty("wildstring.skipNativeBuild").orNull.toBoolean()
android {
    namespace = "com.wildstring.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    buildToolsVersion = "36.1.0"
    if (buildNativeReader) {
        ndkVersion = "30.0.16248370"
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "4.1.2"
            }
        }
    }
    defaultConfig {
        if (buildNativeReader) {
            externalNativeBuild {
                cmake {
                    // Keep the other APKs' existing JNI dependencies and ABI filters intact.
                    abiFilters("arm64-v8a")
                    arguments("-DANDROID_STL=c++_static", "-DCMAKE_C_VISIBILITY_PRESET=hidden", "-DCMAKE_CXX_VISIBILITY_PRESET=hidden")
                }
            }
        }
        applicationId = "com.wildstring.app"
        manifestPlaceholders["appName"] = "撒野"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = "0.14.4"
        buildConfigField("String", "GIT_SHA", buildStringLiteral(gitSha))
        buildConfigField("String", "COMMIT_TIME", buildStringLiteral(commitTime))
        buildConfigField("boolean", "BUILD_DIRTY", buildDirty.toString())
        testInstrumentationRunner = "com.wildstring.app.WildStringTestRunner"
    }
    val signingValues = listOf("ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
        .map { providers.environmentVariable(it).orNull }
    require(signingValues.all { it == null } || signingValues.all { !it.isNullOrBlank() }) {
        "Set all four ANDROID signing environment variables, or none"
    }
    if (signingValues.all { it != null }) signingConfigs.create("release") {
        storeFile = file(signingValues[0]!!)
        storePassword = signingValues[1]
        keyAlias = signingValues[2]
        keyPassword = signingValues[3]
    }
    providers.environmentVariable("ANDROID_DEV_KEYSTORE_PATH").orNull?.let { path ->
        signingConfigs.getByName("debug").storeFile = file(path)
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            manifestPlaceholders["appName"] = "撒野 Dev"
        }
        release {
            manifestPlaceholders["appName"] = "撒野"
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("../../tests/fixtures/audio"))
    sourceSets.getByName("test").resources.srcDir(rootProject.file("../../tests/fixtures/audio"))
    // Pure-Kotlin test helpers used by both the JVM unit tests and the instrumented tests.
    sourceSets.getByName("test").kotlin.srcDir("src/sharedTest/kotlin")
    sourceSets.getByName("androidTest").kotlin.srcDir("src/sharedTest/kotlin")
    testOptions.unitTests.isIncludeAndroidResources = true
    splits {
        abi {
            isEnable = enableAbiSplits
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    lint { abortOnError = true }
}
val recordScreens = providers.gradleProperty("roborazzi.test.record").map { it.toBooleanStrict() }.orElse(false)
// Use the variant's compiled classes and packaged Android resources once for both test tasks.
val screenSuite = "com.wildstring.app.WildStringScreensTest"
tasks.register<Test>("verifyRoborazziDebug") {
    group = "verification"
    description = "Compare the phone and tablet screens against reviewed Roborazzi references"
    val unit = tasks.named<Test>("testDebugUnitTest").get()
    testClassesDirs = unit.testClassesDirs
    classpath = unit.classpath
    filter.includeTestsMatching(screenSuite)
    shouldRunAfter(unit)
}
tasks.withType<Test>().configureEach {
    if (name == "testDebugUnitTest") filter.excludeTestsMatching(screenSuite)
    // A normal JVM run must verify, never silently rewrite the reviewed references.
    val record = recordScreens.get()
    systemProperty("roborazzi.test.record", record)
    systemProperty("roborazzi.test.verify", !record)
    systemProperty("roborazzi.compare.output.dir", "build/outputs/roborazzi")
    if (record) {
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Recording screenshot references") { true }
    } else {
        inputs.files(fileTree("src/test/snapshots") { include("*.png") }).withPathSensitivity(PathSensitivity.RELATIVE)
    }

    // Resolve the sandbox SDK through Gradle locks and checksum verification, never Robolectric's downloader.
    inputs.files(robolectricSdk)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricSdk.singleFile.parent)
}
hilt {
    enableAggregatingTask = false
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }
dependencies {
    implementation(libs.core)
    implementation(libs.zxing)
    implementation(libs.ink.brush)
    implementation(libs.ink.strokes)
    implementation(libs.ink.storage)
    implementation(libs.ink.geometry)
    implementation(libs.ink.recognition)
    implementation(libs.commonmark)
    implementation(libs.commonmark.tables)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.media3.player)
    implementation(libs.media3.session)
    implementation(libs.media3.okhttp)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.okhttp)
    implementation(libs.coil)
    implementation(libs.coroutines)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.test)
    testImplementation(libs.android.test)
    testImplementation(libs.espresso)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    add(robolectricSdk.name, libs.robolectric.sdk)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.test)
    androidTestImplementation(libs.android.test)
    androidTestImplementation(libs.test.runner)
    // Compose otherwise pulls Espresso 3.5, whose hidden input API was removed in API 37.
    androidTestImplementation(libs.espresso)
    androidTestImplementation(libs.mockwebserver)
    debugImplementation(libs.compose.tooling)
    debugImplementation(libs.compose.test.manifest)
}
