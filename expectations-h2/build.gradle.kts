dependencies {
    api(project(":expectations-core"))
    api(project(":expectations-jdbc"))
    implementation(project(":expectations-sql"))
    testImplementation(project(":testkit"))
    testImplementation("com.h2database:h2:2.3.232")
    implementation("com.h2database:h2:2.3.232")
}
