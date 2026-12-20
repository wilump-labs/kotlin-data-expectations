plugins { application }

application { mainClass.set("io.github.kdataexpectations.trinodemo.TrinoIcebergDemoKt") }

dependencies {
    implementation(project(":expectations-core"))
    implementation(project(":expectations-sql"))
    implementation(project(":expectations-trino"))
    implementation(project(":expectations-yaml"))
    implementation("io.trino:trino-jdbc:477")
}
