# Runnable data expectations demo

The console sample seeds deterministic dummy observations, runs the public validator on
committed data, and prints the rule status and observed metrics. H2 is the default
and requires no external database, Docker or cloud credentials. The MySQL profile
uses a dedicated disposable local database supplied by Compose.

```bash
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=valid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=insufficient-history'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=reload'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid-config'
```

Use `--demo.report-path=demo-report.json` to write JSON. By default the five
scenarios compare actual results to independent golden fixtures. Intentional
violations or expected stale configuration return exit 0 when the expected
results match. `--demo.strict=true` applies a strict policy and returns 2 for
non-PASS reports. Unexpected execution failure returns 1.

Use `--demo.config-path=/path/to/expectations.yaml` to validate a real external
configuration file. The built-in fixture assertion is still enabled; to explore a
modified suite or threshold independently, add `--demo.verify-fixtures=false`.
The reload and invalid-config scenarios create a disposable copy before changing
a file, so the original configuration remains intact.

## Packaged application

```bash
./gradlew :examples:demo-app:bootJar
java -jar examples/demo-app/build/libs/expectations-demo.jar --demo.scenario=invalid --demo.report-path=demo-report.json
java -jar examples/demo-app/build/libs/expectations-demo.jar --demo.scenario=invalid --demo.strict=true
./gradlew :examples:demo-app:packagedSmokeTest
```

## MySQL profile

```bash
docker compose -f examples/demo-app/compose.yaml up -d --wait
./gradlew :examples:demo-app:bootRun --args='--spring.profiles.active=mysql --demo.scenario=invalid'
docker compose -f examples/demo-app/compose.yaml down
```

Compose listens on loopback port 33306 and uses a disposable in-memory MySQL
storage mount. The seed account uses the fixed demo database and checks a marker
created by Compose before it modifies any fixture tables. Validation uses a
separate SELECT-only account. External JDBC URL overrides are rejected.

## Spring Boot host and EKS configuration

The library's auto-configuration creates a validator when the host supplies a
`DataSourceRegistry`, `RuleRegistry` and `ConfigSource`. The host can provide a
`ConfigSource` directly or set `data.expectations.config.path` (environment variable
`DATA_EXPECTATIONS_CONFIG_PATH`). The sample shows a seeded host, and its
`eks/` directory illustrates a ConfigMap volume mounted at a directory instead
of a file subPath. These manifests are illustrative and should be wired to the
host application image and actual data-source registration.
