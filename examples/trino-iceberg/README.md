# Trino and Iceberg validation demo

The demo writes eight deterministic observations to an Iceberg table and runs two YAML suites through the Trino JDBC adapter. One suite pins the current Iceberg snapshot. The other uses a parameterized query dataset and a custom `unexpected_rows` query with a one-row diagnostic sample.

## Run locally

Use Java 17 or newer, Docker, and Docker Compose from the repository root. The stack pins Trino and JDBC to 477, Iceberg REST to 1.10.0, and SeaweedFS to 4.05 for its S3-compatible warehouse. Compose publishes only Trino on an automatically assigned loopback port.

```bash
docker compose -p kde-trino-demo -f examples/trino-iceberg/compose.yaml up -d --wait
trino_endpoint=$(docker compose -p kde-trino-demo -f examples/trino-iceberg/compose.yaml port trino 8080)
export TRINO_DEMO_PORT=${trino_endpoint##*:}

./gradlew :examples:trino-iceberg:installDist
demo=examples/trino-iceberg/build/install/trino-iceberg/bin/trino-iceberg
"$demo" seed
"$demo" valid
"$demo" invalid examples/trino-iceberg/src/main/resources/expectations.yaml
```

The example also runs with `./gradlew :examples:trino-iceberg:run --args='valid'` after seeding. The optional second argument reads external YAML for the same fixture checks. The bundled YAML is used by default. [YAML configuration](src/main/resources/expectations.yaml) · [Fixture SQL](src/main/resources/observations.sql)

`seed` uses the local `fixture_admin` principal and creates `iceberg.trino_iceberg_demo.observations` if it is absent. Validation opens separate connections as the `fixture_reader` principal. The Docker stack uses fixture-only credentials and an ephemeral warehouse. Clean up this fixture with the command below.

```bash
docker compose -p kde-trino-demo -f examples/trino-iceberg/compose.yaml down --volumes
```

## Expected results

| Scenario | Snapshot suite | Statement suite |
| --- | --- | --- |
| `valid` | All four checks PASS | Both checks PASS |
| `invalid` | `amount-range` and `rolling-change` each FAIL with one violation. Row count and freshness PASS. | `unexpected-value` FAILS with one violation and one projected sample. Query row count PASS. |

Each invocation checks the expected statuses, violation counts, rolling deviation and projected sample. It exits successfully when the results match the selected scenario, including the intentional failures in `invalid`. The output shows the consistency evidence, query IDs and diagnostic metrics. The scoped validation examines the last hour of each four-hour series. The rolling baseline uses the three earlier rows, yielding a 1% deviation for `valid` and 40% for `invalid`.

## Configure another Trino source

Register `TrinoAdapter` with a `DataSource` that connects an independent read-only principal. Give it SELECT on the intended relations and the metadata needed for the selected consistency mode. The demo grants `fixture_reader` read-only access to its `iceberg` and `system` catalogs. Structured Trino YAML relations supply `catalog`, `schema`, and `name`. The `iceberg` label comes from the Trino catalog configuration.

`consistency: snapshot` selects the current `main` reference of a direct Iceberg table, with version pinning for the suite's reads. Query datasets, views, and custom SELECTs use `consistency: statement`. Enable `allowNativeSql` on a source only for trusted configurations that use the supported read-only SQL subset. The custom query declares `platform: trino`, its effective target, and its own scope expressed as bound parameters. The statement suite evaluates each query independently. [Adapter support and limits](../../docs/examples/README.md#어댑터-기능-범위)

The example registers `TrinoQueryStatusObserver` with a dedicated unpooled Trino data source that can see the validation queries. A cancellation whose server outcome remains unknown reports `CANCEL_UNCONFIRMED`. The separate `queryObserver` callback prints query statistics when the driver exposes them. The coordinator's `query_max_scan_physical_bytes` session property supplies the cooperative scan termination threshold. An application can set `maxScanBytes` on the adapter to require an existing threshold of that value or lower. [Trino JDBC](https://trino.io/docs/477/client/jdbc.html) · [Iceberg connector](https://trino.io/docs/477/connector/iceberg.html)

For portable NULL ratio, AVG, rolling and previous-period checks on Trino 477, set `deprecated.legacy-arithmetic-decimal-operators=true` in the coordinator configuration. The sample Compose enables it. The adapter checks exact multiplication semantics before evaluating these rules.
