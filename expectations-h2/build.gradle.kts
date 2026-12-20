dependencies {
    api(project(":expectations-core"))
    api(project(":expectations-jdbc"))
    implementation(project(":expectations-sql"))
    testImplementation(project(":testkit"))
    testImplementation("com.h2database:h2:2.3.232")
    testImplementation("com.zaxxer:HikariCP:6.3.3")
    implementation("com.h2database:h2:2.3.232")
}
