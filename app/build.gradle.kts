import java.util.Properties
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keyPropertiesFile = rootProject.file("key.properties")
val keyProperties = Properties().apply {
    if (keyPropertiesFile.exists()) {
        keyPropertiesFile.inputStream().use(::load)
    }
}

val androidRsync = "com.nerdoftheherd:android-rsync:3.5.2"
val androidDropbear = "com.nerdoftheherd:android-dropbear:2026.94"

abstract class GenerateLibraryLicenses : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val appLicense: RegularFileProperty

    @get:Input
    abstract val libraries: ListProperty<String>

    @get:Input
    abstract val nativeLibraries: ListProperty<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val packagedLibraries = libraries.get()
        val nativeNotices = nativeLibraries.get()
        val apacheLibraries = packagedLibraries - nativeNotices.toSet()
        val unrecognized = apacheLibraries.filterNot { library ->
            val (group, module) = library.split(':')
            group.startsWith("androidx.") ||
                (group == "org.jetbrains.kotlin" && module.startsWith("kotlin-stdlib")) ||
                (group == "org.jetbrains.kotlinx" && module.startsWith("kotlinx-coroutines-")) ||
                (group == "org.jetbrains" && module == "annotations") ||
                (group == "com.google.guava" && module == "listenablefuture") ||
                (group == "com.journeyapps" && module == "zxing-android-embedded") ||
                (group == "com.google.zxing" && module == "core")
        }
        check(unrecognized.isEmpty()) { "Add license notices for: ${unrecognized.joinToString()}" }
        val output = outputDirectory.file("licenses/apache-libraries.txt").get().asFile
        output.parentFile.mkdirs()
        output.writeText(apacheLibraries.joinToString("\n", postfix = "\n"))
        appLicense.get().asFile.copyTo(output.resolveSibling("pares-mit.txt"), overwrite = true)
    }
}

android {
    namespace = "com.pares.app"
    compileSdk = 35
    ndkVersion = "29.0.13846066"

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }

    defaultConfig {
        applicationId = "com.pares.app"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "com.pares.app.WorkspaceSmoke"
    }

    signingConfigs {
        if (keyPropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keyProperties.getProperty("storeFile"))
                storePassword = keyProperties.getProperty("storePassword")
                keyAlias = keyProperties.getProperty("keyAlias")
                keyPassword = keyProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keyPropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation(androidRsync)
    implementation(androidDropbear)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

androidComponents {
    onVariants { variant ->
        val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val licenses = tasks.register<GenerateLibraryLicenses>("generate${variantName}LibraryLicenses") {
            appLicense.set(rootProject.layout.projectDirectory.file("LICENSE"))
            libraries.set(variant.runtimeConfiguration.incoming.artifacts.resolvedArtifacts.map { artifacts ->
                artifacts.mapNotNull { artifact ->
                    val module = artifact.id.componentIdentifier as? ModuleComponentIdentifier
                        ?: return@mapNotNull null
                    "${module.group}:${module.module}:${module.version}"
                }.distinct().sorted()
            })
            nativeLibraries.set(listOf(androidRsync, androidDropbear))
            outputDirectory.set(layout.buildDirectory.dir("generated/libraryLicenses/${variant.name}"))
        }
        checkNotNull(variant.sources.assets).addGeneratedSourceDirectory(licenses, GenerateLibraryLicenses::outputDirectory)
    }
}
