dependencies {
    api(project(":expectations-core"))
    api(project(":expectations-yaml"))
    implementation(project(":expectations-sql"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:3.5.7"))
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}
