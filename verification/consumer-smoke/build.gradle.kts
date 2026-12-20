plugins {
    kotlin("jvm") version "2.1.21"
    application
}

repositories {
    mavenLocal()
    mavenCentral()
}

kotlin { jvmToolchain(17) }
application { mainClass.set("ConsumerKt") }

val mysqlOnly by configurations.creating

dependencies {
    implementation("io.github.kdataexpectations:expectations-core:0.1.0")
    implementation("io.github.kdataexpectations:expectations-sql:0.1.0")
    implementation("io.github.kdataexpectations:expectations-yaml:0.1.0")
    implementation("io.github.kdataexpectations:expectations-h2:0.1.0")
    implementation("com.h2database:h2:2.3.232")
    mysqlOnly("io.github.kdataexpectations:expectations-mysql:0.1.0")
    mysqlOnly("io.github.kdataexpectations:expectations-yaml:0.1.0")
}

tasks.register("verifyIsolation") {
    doLast {
        val h2Artifacts = configurations.runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts
            .map { it.moduleVersion.id.name }.toSet()
        val mysqlArtifacts = mysqlOnly.resolvedConfiguration.resolvedArtifacts
            .map { it.moduleVersion.id.name }.toSet()
        check("h2" in h2Artifacts)
        check("mysql-connector-j" !in h2Artifacts)
        check("mysql-connector-j" in mysqlArtifacts)
        check("h2" !in mysqlArtifacts)
        for (artifacts in listOf(h2Artifacts, mysqlArtifacts)) {
            check(artifacts.none { it.startsWith("trino") || it.startsWith("google-cloud-bigquery") ||
                it.startsWith("spring-boot") || it == "testkit" || it == "demo-app" })
        }
        println("Verified adapter dependency isolation")
    }
}
