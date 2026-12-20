val integrationTestSourceSet = sourceSets.create("integrationTest") {
    compileClasspath += sourceSets["main"].output
    runtimeClasspath += sourceSets["main"].output
}
configurations[integrationTestSourceSet.implementationConfigurationName]
    .extendsFrom(configurations.testImplementation.get())
configurations[integrationTestSourceSet.runtimeOnlyConfigurationName]
    .extendsFrom(configurations.testRuntimeOnly.get())

dependencies {
    api(project(":expectations-core"))
    implementation(project(":expectations-sql"))
    implementation("io.trino:trino-jdbc:477")
    "integrationTestImplementation"(project(":testkit"))
    "integrationTestImplementation"("org.testcontainers:trino:1.20.6")
}

tasks.register<Test>("integrationTest") {
    description = "Runs the Trino 477 adapter against Iceberg REST 1.10.0 and SeaweedFS 4.05."
    group = "verification"
    testClassesDirs = integrationTestSourceSet.output.classesDirs
    classpath = integrationTestSourceSet.runtimeClasspath
    shouldRunAfter(tasks.named("test"))
}
