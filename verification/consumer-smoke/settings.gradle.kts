rootProject.name = "consumer-smoke"
if (providers.gradleProperty("useComposite").orNull == "true") {
    includeBuild("../..")
}
