plugins {
    id("com.android.library")
    `maven-publish`
    id("org.jetbrains.kotlinx.binary-compatibility-validator") version "0.18.1"
}

group = "com.purpleume"
version = "0.1.0-beta.4" // the same as SDK_VERSION in Room.kt

// LICENSE and NOTICE (Apache-2.0, Purple Computer, Inc.) travel inside the AAR's classes.jar and
// the sources jar as Java resources. They live under a path of their own, not META-INF/LICENSE,
// so an app that bundles other libraries does not hit a duplicate-file packaging conflict.
val licenseResources: File = layout.buildDirectory.dir("generated/licenseResources").get().asFile
val copyLicenseFiles by tasks.registering(Copy::class) {
    from(rootProject.file("LICENSE"), rootProject.file("NOTICE"))
    into(File(licenseResources, "META-INF/com.purpleume.rtc"))
}

android {
    namespace = "com.purpleume.rtc"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests {
            // android.util.Log and friends return defaults instead of throwing on the JVM.
            isReturnDefaultValues = true
        }
    }
    lint {
        abortOnError = true
        // Every version in this build is pinned on purpose (the WebRTC milestone matches the iOS
        // SDK; compileSdk is the platform installed on the build machines). "A newer version
        // exists" is therefore not actionable here; upgrades are deliberate changes.
        disable += listOf("GradleDependency", "NewerVersionAvailable")
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// The LICENSE / NOTICE copies go into the AAR and the sources JAR as Java resources. AGP 9
// removed the old `sourceSets.main.resources.srcDir` path (it fails with a cast error), so the
// directory is added through the Variant API for every variant.
androidComponents {
    onVariants { variant ->
        licenseResources.mkdirs() // a static source directory has to exist; copyLicenseFiles fills it
        variant.sources.resources?.addStaticSourceDirectory(licenseResources.absolutePath)
    }
}

tasks.named("preBuild") { dependsOn(copyLicenseFiles) }
tasks.matching { it.name == "sourceReleaseJar" || (it.name.startsWith("process") && it.name.endsWith("JavaRes")) }
    .configureEach { dependsOn(copyLicenseFiles) }
// Resources do not end up in AGP's sources jar, so the files are added to it here.
tasks.withType<Jar>().matching { it.name == "sourceReleaseJar" }.configureEach { from(licenseResources) }

dependencies {
    // libwebrtc M144 (same M number as the iOS SDK: webrtc-sdk/Specs 144.7559.15).
    api("io.github.webrtc-sdk:android:144.7559.15")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // The android.jar on the unit-test classpath only has org.json stubs.
    testImplementation("org.json:json:20240303")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.purpleume"
            artifactId = "rtc"
            version = project.version.toString()
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("purpleUMe RTC Android SDK")
                description.set("Android client SDK for purpleUMe rooms (signaling protocol v1).")
                licenses {
                    license {
                        name.set("Apache-2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                url.set("https://purpleume.com/docs/android-sdk/")
                scm {
                    url.set("https://github.com/purple-computer/purpleume-android-sdk")
                    connection.set("scm:git:https://github.com/purple-computer/purpleume-android-sdk.git")
                    developerConnection.set("scm:git:ssh://git@github.com/purple-computer/purpleume-android-sdk.git")
                }
                organization {
                    name.set("Purple Computer, Inc.")
                    url.set("https://purpleume.com")
                }
                developers {
                    developer {
                        name.set("Purple Computer, Inc.")
                        email.set("support@purpleume.com")
                    }
                }
            }
        }
    }
    repositories {
        // Local directory only. scripts/sdk/android-maven.sh of the main repository copies it to
        // https://purpleume.com/maven.
        maven {
            name = "local"
            url = uri(rootProject.layout.buildDirectory.dir("repo"))
        }
    }
}

// --- Public API compatibility (binary-compatibility-validator) -------------------------------
// The plugin configures itself only next to the kotlin-android plugin, which AGP 9's built-in
// Kotlin does not apply, so its tasks are wired here by hand on the release classes.
// `./gradlew :rtc:apiDump` writes api/rtc.api after an intended API change; `apiCheck` (run by
// `check` and before every unit-test run) fails on any other change of the public API.
val apiValidatorRuntime: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    // What the plugin would add itself; the metadata reader matches the Kotlin of AGP 9.2 (2.2.10).
    apiValidatorRuntime("org.jetbrains.kotlin:kotlin-metadata-jvm:2.2.10")
    apiValidatorRuntime("org.ow2.asm:asm:9.6")
    apiValidatorRuntime("org.ow2.asm:asm-tree:9.6")
}
val apiBuild by tasks.registering(kotlinx.validation.KotlinApiBuildTask::class) {
    dependsOn("compileReleaseKotlin")
    inputClassesDirs.from(layout.buildDirectory.dir("intermediates/built_in_kotlinc/release/compileReleaseKotlin/classes"))
    outputApiFile.set(layout.buildDirectory.file("api/rtc.api"))
    runtimeClasspath.from(apiValidatorRuntime)
}
val apiCheck by tasks.registering(kotlinx.validation.KotlinApiCompareTask::class) {
    projectApiFile.set(layout.projectDirectory.file("api/rtc.api"))
    generatedApiFile.set(apiBuild.flatMap { it.outputApiFile })
}
tasks.register<Copy>("apiDump") {
    from(apiBuild.flatMap { it.outputApiFile })
    into(layout.projectDirectory.dir("api"))
}
tasks.named("check") { dependsOn(apiCheck) }
tasks.matching { it.name == "testDebugUnitTest" }.configureEach { dependsOn(apiCheck) }
