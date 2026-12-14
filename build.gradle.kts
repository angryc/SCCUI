import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
}

repositories {
    google()
    mavenCentral()
}

val composeVersion = extra["compose.version"] as String

// Installer version, e.g. ./gradlew packageDmg -PappVersion=1.2.0 (CI takes it from the v* tag).
// Installers only accept MAJOR.MINOR.PATCH, so a suffix like "-beta13" is dropped here.
val appVersion = ((findProperty("appVersion") as String?)?.takeIf { it.isNotBlank() } ?: "1.1.0").substringBefore('-')

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material:material:$composeVersion")
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    // USB HID access to the converter (MIT; bundles hidapi for Windows, macOS and Linux)
    implementation("org.hid4java:hid4java:0.8.0")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

compose.desktop {
    application {
        mainClass = "MainKt"

        nativeDistributions {
            includeAllModules = true
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "SCCUI"
            packageVersion = appVersion
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))

            windows {
                menu = true
                // see https://wixtoolset.org/documentation/manual/v3/howtos/general/generate_guids.html
                upgradeUuid = "61DAB35E-17CB-43B0-81D5-B30E1C0830FA"
            }
        }
    }
}

// The bundled Linux tools (scas, scwr, ...) are 32-bit programs: the DEB pulls in the
// 32-bit C and C++ runtimes so they run on 64-bit systems (needs multiarch i386 enabled).
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
    if (name == "packageDeb" || name == "packageReleaseDeb") {
        freeArgs.addAll("--linux-package-deps", "libc6:i386,libstdc++6:i386,libusb-0.1-4:i386,libhidapi-libusb0")
    }
}
