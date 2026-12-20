rootProject.name = "kotlin-data-expectations"
include(
    "expectations-core", "expectations-sql", "expectations-jdbc",
    "expectations-mysql", "expectations-h2", "expectations-trino", "expectations-yaml",
    "expectations-spring-boot", "testkit", "examples:demo-app", "examples:trino-iceberg"
)
