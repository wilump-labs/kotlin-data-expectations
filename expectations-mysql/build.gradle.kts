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
    api(project(":expectations-jdbc"))
    implementation(project(":expectations-sql"))
    runtimeOnly("com.mysql:mysql-connector-j:8.4.0")
    testImplementation(project(":testkit"))
    "integrationTestImplementation"(project(":testkit"))
    "integrationTestImplementation"("com.mysql:mysql-connector-j:8.4.0")
    "integrationTestImplementation"("org.testcontainers:mysql:1.21.4")
    "integrationTestImplementation"("org.testcontainers:junit-jupiter:1.21.4")
}

tasks.register<Test>("integrationTest") {
    description = "Runs the MySQL adapter against real MySQL servers."
    group = "verification"
    testClassesDirs = integrationTestSourceSet.output.classesDirs
    classpath = integrationTestSourceSet.runtimeClasspath
    shouldRunAfter(tasks.named("test"))
    useJUnitPlatform()
}
