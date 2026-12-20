import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.1.21" apply false
    id("org.springframework.boot") version "3.5.7" apply false
    id("org.jetbrains.kotlinx.binary-compatibility-validator") version "0.18.1"
}

apiValidation {
    ignoredProjects.addAll(listOf("testkit", "examples", "demo-app", "trino-iceberg"))
}

allprojects {
    group = "io.github.kdataexpectations"
    version = "0.2.0"
    repositories { mavenCentral() }
}

subprojects {
    if (name == "examples") return@subprojects
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "java-library")
    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(17)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
            javaParameters.set(true)
        }
    }
    dependencies {
        "testImplementation"(kotlin("test-junit5"))
        "testImplementation"(platform("org.junit:junit-bom:5.11.4"))
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }
    tasks.withType<Test>().configureEach {
        providers.gradleProperty("testJavaVersion").orNull?.let { version ->
            val toolchains = project.extensions.getByType<JavaToolchainService>()
            javaLauncher.set(toolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(version.toInt())) })
        }
        useJUnitPlatform()
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
    if (name.startsWith("expectations-")) {
        apply(plugin = "maven-publish")
        extensions.configure<PublishingExtension> {
            publications {
                create<MavenPublication>("maven") {
                    from(components["java"])
                }
            }
        }
    }
}
