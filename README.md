# Kotlin Data Expectations

A Kotlin/JVM library for declarative, SQL-backed data quality checks. Inspired by [dbt-expectations](https://github.com/metaplane/dbt-expectations) and [Great Expectations](https://github.com/great-expectations/great_expectations), it provides a native Kotlin API, external YAML configuration and validation on MySQL, H2, and Trino with Iceberg.

## Modules

| Artifact | Purpose |
| --- | --- |
| expectations-core | Rules, configuration model, validation results, adapter and provider SPI |
| expectations-sql | Bundled rules and SQL plan compilation |
| expectations-jdbc | Shared JDBC execution infrastructure |
| expectations-mysql | MySQL JDBC adapter |
| expectations-h2 | Native H2 JDBC adapter |
| expectations-trino | Trino JDBC adapter with Iceberg snapshot pinning |
| expectations-yaml | YAML parsing and atomic configuration reload |
| expectations-spring-boot | Optional Spring Boot configuration |

The public validation API is independent of Spring and database drivers. An application's registry supplies its own adapter and DataSource. BigQuery is planned for v0.3.

For a detailed guide to all supported rules, configuration, custom providers, Spring and Kubernetes integration, see [Usage and syntax examples](docs/examples/README.md). The [all-rules YAML example](docs/examples/all-rules-h2.yaml) is runnable with the H2 demo.

## Run the example

Java 17 or newer is required. The sample application uses deterministic synthetic data.

```bash
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=valid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=insufficient-history'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=reload'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid-config'
```

The default profile runs on an embedded H2 database. The MySQL demo uses the disposable, localhost-only database defined in [examples/demo-app/compose.yaml](examples/demo-app/compose.yaml).

```bash
docker compose -f examples/demo-app/compose.yaml up -d --wait
./gradlew :examples:demo-app:bootRun --args='--spring.profiles.active=mysql --demo.scenario=invalid'
docker compose -f examples/demo-app/compose.yaml down
```

The Trino demo uses a pinned Trino coordinator, Iceberg REST catalog, and S3-compatible object store. It runs a snapshot suite and a statement suite against the same dummy Iceberg table. [Trino and Iceberg demo](examples/trino-iceberg/README.md)

## Configuration

A suite selects a registered data source, a relation, and one or more expectations. External YAML can be updated independently of the application executable. For example, a rolling price deviation rule compares the current observation with the mean of the preceding 24 rows within its series.

```yaml
schemaVersion: 1
suites:
  - id: observations
    dataSource: metrics
    dataset:
      relation:
        schema: analytics
        name: daily_metrics
    checks:
      - id: minimum-volume
        type: row_count_between
        min: 1
      - id: deviation
        type: rolling_mean_deviation
        column: metric_value
        partitionBy: [series_id]
        orderBy: [observed_at]
        previousRows: 24
        minBaselineSamples: 24
        thresholdPercent: 20
        direction: both
        severity: warning
```

Use a read-only account for validation. Structured relation checks use snapshot consistency by default on MySQL InnoDB, native embedded H2, and direct Iceberg tables in Trino. H2 detects table metadata changes during the run. Trino pins the current Iceberg snapshot. Views, query datasets, and custom SELECT rules require explicit statement consistency. Native SQL requires source-level opt-in and the supported read-only SQL subset. The caller decides how to handle the returned PASS, WARN, FAIL, ERROR or SKIPPED status.

Consecutive portable row count, NULL count and ratio, and ungrouped exact-numeric aggregate rules can share one query in a MySQL or H2 snapshot. Each rule keeps its own results and may report the same execution ID as another rule. Sampled, grouped, and native SQL rules execute separately.

### Bundled expectations

| Rule type | Main options |
| --- | --- |
| `column_exists`, `required_columns` | `column` or `columns` |
| `row_count_between`, `grouped_row_count_between` | `min`/ `max`, optional group-specific `groupBy` |
| `not_null`, `null_ratio_between` | `column`, ratio bounds from 0 to 1 |
| `values_between`, `values_in_set` | `column`, bounds or `values` |
| `column_pair_comparison` | `left`, `right`, `op` (`eq`, `ne`, `gt`, `ge`, `lt`, `le`) |
| `unique`, `compound_unique` | `column` or `columns` |
| `aggregate_between` | `aggregate` (count, sum, min, max, avg), optional `column`/ `groupBy`, bounds |
| `freshness` | `column`, ISO duration `maxAge`, optional `futureTolerance` |
| `required_time_buckets` | `timestampColumn`, `bucket` (hour/day), explicit time scope |
| `rolling_mean_deviation` | `column`, `orderBy`, `previousRows`, `thresholdPercent`, optional `partitionBy` |
| `previous_period_change` | `aggregate`, optional `column`/ `groupBy`, `thresholdPercent`, explicit time scope |
| `unexpected_rows` | `platform`, `effectiveTarget`, `sql`, optional `bind` |

A rolling baseline excludes the current observation and requires sufficient previous samples. The evaluation interval is half-open, with history before its start available for baseline computation. For relative changes, a threshold of `20` means a 20 percent change; equality meets the violation threshold. `direction` supports both, above and below. Insufficient history and undefined zero baselines produce SKIPPED by default, with an explicit failure policy available.

Value rules ignore NULL by default (`nullPolicy: ignore`), or evaluate it as a failure (`nullPolicy: fail`). `noDataPolicy: fail` can turn unassessed data into a rule failure. For supported row-level rules, `maxFailures` and `maxFailureRatio` specify tolerated counts and ratios. `severity: warning` reports a violation as WARN. Numeric and temporal inputs are typed; portable decimals and temporal precision must fit the adapter contract. Instant and local date-time runtime parameters accept microsecond precision. Execution reference time is truncated to microseconds.

Failure samples are disabled by default. For supported row predicates and `unexpected_rows`, `sampleLimit` (1–20) and `sampleColumns` enable a bounded projection. Unsupported sample requests are rejected. Custom native SQL uses a conservative read-only SELECT subset with bound values; provide an independent SELECT-only principal and opt in per registered source.

The JDBC adapters use cooperative query deadlines and restore or dispose of their owned connections; the exact driver/pool cancellation behavior is part of the execution evidence. Supply an adapter discardConnection callback that physically evicts a damaged pooled connection. If its eviction or abort cannot be confirmed, the adapter reports RESOURCE_ERROR and avoids ordinary pool return. A requested guaranteed deadline is rejected when the independent DataSource cannot provide it.

## Integration

Declare the desired adapter and built-in rule/configuration modules, for example:

```kotlin
dependencies {
    implementation("io.github.kdataexpectations:expectations-core:0.2.0")
    implementation("io.github.kdataexpectations:expectations-sql:0.2.0")
    implementation("io.github.kdataexpectations:expectations-yaml:0.2.0")
    implementation("io.github.kdataexpectations:expectations-mysql:0.2.0")
}
```

For a local checkout, include the library build with `includeBuild("path/to/kotlin-data-expectations")` in the consumer's settings file or run `./gradlew publishToMavenLocal`.

```kotlin
import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.mysql.MysqlAdapter
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import java.nio.file.Path

val validator = Validator(
    DataSourceRegistry.of("metrics" to MysqlAdapter(dataSource)),
    RuleRegistry.of(BuiltInRules.providers()),
    YamlFileConfigSource(Path.of("/etc/data-expectations/expectations.yaml"))
)
val report = validator.validate(ValidationRequest("observations"))
```

## Verify

```bash
./gradlew check
./gradlew :expectations-mysql:integrationTest
./gradlew :expectations-trino:integrationTest
./gradlew :examples:demo-app:packagedSmokeTest
./gradlew build publishToMavenLocal
```

The MySQL and Trino integration tasks require a working Docker runtime. The H2 adapter and default demo run without Docker. [H2 and MySQL sample](examples/demo-app/README.md) · [Trino and Iceberg sample](examples/trino-iceberg/README.md)

## Development handoff

- [Architecture and implementation plan](handoff/2026-12-20-kotlin-data-expectations.md)
- [Independent plan review](handoff/2026-12-20-kotlin-data-expectations-review.md)
- [v0.1 implementation and verification record](handoff/2026-12-20-kotlin-data-expectations-v0.1-verification.md)
- [Cloud session continuation prompt](handoff/cloud-prompt.md)
