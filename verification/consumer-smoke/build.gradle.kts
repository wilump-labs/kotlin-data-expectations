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
val trinoSmoke = sourceSets.create("trinoSmoke")
val trinoImplementation = trinoSmoke.implementationConfigurationName
val libraryVersion = "0.2.0"

dependencies {
    implementation("io.github.kdataexpectations:expectations-core:$libraryVersion")
    implementation("io.github.kdataexpectations:expectations-sql:$libraryVersion")
    implementation("io.github.kdataexpectations:expectations-yaml:$libraryVersion")
    implementation("io.github.kdataexpectations:expectations-h2:$libraryVersion")
    implementation("com.h2database:h2:2.3.232")
    mysqlOnly("io.github.kdataexpectations:expectations-mysql:$libraryVersion")
    mysqlOnly("io.github.kdataexpectations:expectations-yaml:$libraryVersion")
    add(trinoImplementation, "io.github.kdataexpectations:expectations-sql:$libraryVersion")
    add(trinoImplementation, "io.github.kdataexpectations:expectations-trino:$libraryVersion")
    add(trinoImplementation, "io.github.kdataexpectations:expectations-yaml:$libraryVersion")
}

tasks.register<JavaExec>("runTrino") {
    classpath = trinoSmoke.runtimeClasspath
    mainClass.set("TrinoConsumerKt")
}

tasks.register("verifyIsolation") {
    doLast {
        val h2Artifacts = configurations.runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts
            .map { it.moduleVersion.id.name }.toSet()
        val mysqlArtifacts = mysqlOnly.resolvedConfiguration.resolvedArtifacts
            .map { it.moduleVersion.id.name }.toSet()
        val trinoArtifacts = configurations[trinoSmoke.runtimeClasspathConfigurationName]
            .resolvedConfiguration.resolvedArtifacts.map { it.moduleVersion.id.name }.toSet()
        check("h2" in h2Artifacts)
        check("mysql-connector-j" !in h2Artifacts)
        check("mysql-connector-j" in mysqlArtifacts)
        check("h2" !in mysqlArtifacts)
        for (artifacts in listOf(h2Artifacts, mysqlArtifacts)) {
            check("trino-jdbc" !in artifacts && "expectations-trino" !in artifacts)
        }
        check("trino-jdbc" in trinoArtifacts)
        check(trinoArtifacts.none { it in setOf("h2", "mysql-connector-j", "expectations-h2", "expectations-mysql") })
        for (artifacts in listOf(h2Artifacts, mysqlArtifacts, trinoArtifacts)) {
            check(artifacts.none { it.startsWith("google-cloud-bigquery") || it.startsWith("spring-boot") ||
                it in setOf("testkit", "demo-app", "trino-iceberg") })
        }
        println("Verified adapter dependency isolation")
    }
}
