import groovy.json.JsonSlurper

plugins { id("org.springframework.boot") }

dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:3.5.7"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation(project(":expectations-core"))
    implementation(project(":expectations-sql"))
    implementation(project(":expectations-yaml"))
    implementation(project(":expectations-spring-boot"))
    implementation(project(":expectations-h2"))
    implementation(project(":expectations-mysql"))
    implementation("com.h2database:h2:2.3.232")
    implementation("com.mysql:mysql-connector-j:8.4.0")
    implementation("com.fasterxml.jackson.core:jackson-databind")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

sourceSets.main { resources.srcDir(rootProject.file("examples/fixtures")) }
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName.set("expectations-demo.jar")
}

tasks.register("packagedSmokeTest") {
    group = "verification"
    description = "Runs each deterministic scenario using the packaged application."
    dependsOn("bootJar")
    doLast {
        val jar = layout.buildDirectory.file("libs/expectations-demo.jar").get().asFile
        val reportDir = layout.buildDirectory.dir("smoke-reports").get().asFile
        reportDir.mkdirs()
        val scenarios = listOf("valid", "invalid", "insufficient-history", "reload", "invalid-config")
        for (scenario in scenarios) {
            val report = reportDir.resolve("$scenario.json")
            val result = ProcessBuilder("java", "-jar", jar.absolutePath,
                "--demo.scenario=$scenario", "--demo.report-path=${report.absolutePath}")
                .redirectErrorStream(true).inheritIO().start().waitFor()
            check(result == 0) { "Scenario $scenario exited $result" }
            check(report.isFile && report.length() > 0) { "Missing report for $scenario" }
            val parsed = JsonSlurper().parse(report) as Map<*, *>
            check(parsed["scenario"] == scenario)
            val reports = (parsed["reports"] as List<*>).map { it as Map<*, *> }
            check(reports.isNotEmpty())
            if (scenario == "reload") {
                check(reports.size == 2 && reports[0]["configHash"] != reports[1]["configHash"])
                check(reports.map { it["status"] } == listOf("WARN", "PASS"))
            } else if (scenario == "invalid-config") {
                check(reports.map { it["status"] } == listOf("PASS", "ERROR", "PASS"))
                check(reports[0]["configHash"] == reports[1]["configHash"] &&
                    reports[1]["configStale"] == true)
            } else {
                val expectedRows = rootProject.file("examples/fixtures/scenarios/expected-results.csv")
                    .readLines().drop(1).filter { it.isNotBlank() }.map { it.split(',') }
                    .filter { it[0] == scenario }
                val results = reports.flatMap { item ->
                    (item["results"] as List<*>).map { result ->
                        val rule = result as Map<*, *>
                        (item["suiteId"] to rule["id"]) to rule
                    }
                }.toMap()
                check(results.size == expectedRows.size)
                for (expected in expectedRows) {
                    val actual = results[expected[1] to expected[2]]
                        ?: error("Missing rule ${expected[2]}")
                    check(actual["status"] == expected[3] &&
                        (actual["violations"] as Number).toLong() == expected[4].toLong()) {
                        "Golden result mismatch for ${expected[2]}"
                    }
                }
            }
        }
        val strict = ProcessBuilder("java", "-jar", jar.absolutePath,
            "--demo.scenario=invalid", "--demo.strict=true")
            .redirectErrorStream(true).inheritIO().start().waitFor()
        check(strict == 2) { "Strict invalid scenario exited $strict instead of 2" }
        val externalFile = reportDir.resolve("external-expectations.yaml")
        rootProject.file("examples/demo-app/src/main/resources/expectations-h2.yaml").copyTo(externalFile, overwrite = true)
        val strictValid = ProcessBuilder("java", "-jar", jar.absolutePath,
            "--demo.scenario=valid", "--demo.strict=true",
            "--demo.config-path=${externalFile.absolutePath}")
            .redirectErrorStream(true).inheritIO().start().waitFor()
        check(strictValid == 0) { "Strict valid external YAML scenario exited $strictValid instead of 0" }
        val failed = ProcessBuilder("java", "-jar", jar.absolutePath,
            "--demo.scenario=unknown-fixture")
            .redirectErrorStream(true).inheritIO().start().waitFor()
        check(failed == 1) { "Unexpected execution error exited $failed instead of 1" }
    }
}
