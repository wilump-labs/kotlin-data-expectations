# Kotlin Data Expectations 사용 가이드 (v0.2)

Kotlin/JVM 애플리케이션에서 데이터 품질 조건을 YAML 또는 Kotlin 모델로 정의하고, 등록된 데이터 소스에 SQL로 검증을 실행한다. 전체 데이터 대신 SQL이 집계한 검사 결과를 받아 `ValidationReport`를 반환한다.

H2 2.3.232, MySQL 8.0.43/8.4.4, Trino 477과 Iceberg REST 1.10.0이 프로젝트의 실제 검증 대상이다. Trino는 SQL 실행 엔진이고 Iceberg는 테이블 형식이다. BigQuery는 v0.3 계획에 속한다.

## 1. 빠르게 실행하기

Java 17 이상을 설치하고 저장소 루트에서 실행한다. 기본 데모는 H2에 고정된 더미 데이터를 생성하므로 외부 DB 없이 동작한다.

```bash
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=valid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=insufficient-history'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=reload'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid-config'
```

17개 내장 규칙과 쿼리 데이터셋 구문을 [all-rules-h2.yaml](./all-rules-h2.yaml)에 모았다. 이 파일은 데모의 여러 테이블을 검증하고 일부 의도적인 위반도 보여 준다. 기본 fixture와 다른 검사 집합이므로 fixture 검증을 비활성화한다.

```bash
./gradlew :examples:demo-app:bootJar
java -jar examples/demo-app/build/libs/expectations-demo.jar --demo.scenario=invalid --demo.config-path=docs/examples/all-rules-h2.yaml --demo.verify-fixtures=false --demo.report-path=build/all-rules-report.json
```

이 명령은 19개 검사를 실행한다. invalid fixture의 예제 결과에서는 quality-rules, temporal-rules 및 native-rule이 FAIL, query-dataset이 PASS이며, 17개 규칙 타입의 SQL 검증에서 ERROR가 발생하지 않는다.

기본 fixture가 제공하는 파라미터는 `windowStart` (2026-01-01T03:00:00Z), `windowEnd` (2026-01-01T04:00:00Z)이며 기준 시각은 2026-01-01T04:00:00Z로 고정된다. 일반 애플리케이션에서는 원하는 파라미터 및 기준 시각을 호출 시 전달한다.

MySQL 데모는 로컬 전용 일회용 DB를 사용한다. Compose 실행에는 Docker가 필요하다.

```bash
docker compose -f examples/demo-app/compose.yaml up -d --wait
./gradlew :examples:demo-app:bootRun --args='--spring.profiles.active=mysql --demo.scenario=invalid'
docker compose -f examples/demo-app/compose.yaml down
```

H2 예제를 MySQL에 적용할 때는 `schema: analytics`를 `schema: expectations_demo`로 변경하고 SQL 본문의 스키마, `effectiveTarget`, `platform: mysql`도 함께 변경한다. DB에 맞는 SQL과 타입을 사용해야 한다.

Trino 예제는 Docker Compose로 Trino 477, Iceberg REST 1.10.0, S3 호환 SeaweedFS 4.05를 실행한다. 별도 쓰기 계정이 dummy Iceberg 테이블을 만들고, 읽기 계정이 snapshot suite와 파라미터가 있는 statement suite를 검증한다. 정상 `valid`는 모든 검사 PASS, `invalid`는 범위·rolling·native 실패 SELECT 검사에서 각각 한 건의 위반을 반환한다. [Compose 및 실행 명령](../../examples/trino-iceberg/README.md) · [실행 YAML](../../examples/trino-iceberg/src/main/resources/expectations.yaml)

## 2. 의존성 및 Kotlin API

Maven 좌표의 버전은 현재 프로젝트의 `0.2.0`이다. 로컬에서 개발한 라이브러리를 사용하려면 아래 명령으로 Maven Local에 발행하고 소비 프로젝트에 `mavenLocal()` 저장소를 등록한다.

```bash
./gradlew publishToMavenLocal
```

```kotlin
dependencies {
    implementation("io.github.kdataexpectations:expectations-core:0.2.0")
    implementation("io.github.kdataexpectations:expectations-sql:0.2.0")
    implementation("io.github.kdataexpectations:expectations-yaml:0.2.0")
    implementation("io.github.kdataexpectations:expectations-mysql:0.2.0")
}
```

H2를 사용한다면 마지막 artifact를 `expectations-h2`로, Trino를 사용한다면 `expectations-trino`로 선택한다. Trino 예제는 `io.trino:trino-jdbc:477`을 애플리케이션 의존성에 명시한다. 애플리케이션에서 대응 JDBC 드라이버 및 연결 풀을 준비하고, 검증 전용 SELECT 권한의 독립적인 `DataSource`를 주입한다. 접속 정보는 호스트가 관리한다.

```kotlin
import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.mysql.MysqlAdapter
import io.github.kdataexpectations.sql.BuiltInRules
import io.github.kdataexpectations.yaml.YamlFileConfigSource
import java.nio.file.Path
import java.time.Instant
import javax.sql.DataSource

fun newValidator(readOnlyDataSource: DataSource, configPath: Path): Validator {
    return Validator(
        DataSourceRegistry.of("metrics" to MysqlAdapter(readOnlyDataSource, allowNativeSql = true)),
        RuleRegistry.of(BuiltInRules.providers()),
        YamlFileConfigSource(configPath),
    )
}

fun validateWindow(validator: Validator): ValidationReport {
    return validator.validate(
        ValidationRequest(
            suiteId = "daily",
            parameters = mapOf(
                "windowStart" to Instant.parse("2026-01-01T03:00:00Z"),
                "windowEnd" to Instant.parse("2026-01-01T04:00:00Z"),
            ),
            referenceTime = Instant.parse("2026-01-01T04:00:00Z"),
        )
    )
}
```

이 예제의 `daily` suite는 [MySQL 데모 설정](../../examples/demo-app/src/main/resources/expectations-mysql.yaml)에 정의되어 있다. 해당 파일에 native SQL 규칙이 포함되어 있어 예제는 `allowNativeSql = true`로 등록한다. 구조화된 일반 규칙만 사용하는 설정에서는 기본값 false로 유지할 수 있다. 설정 전체가 검증되므로 호출할 suite 외의 잘못된 정의 역시 설정 오류를 일으킨다.

데이터 적재 직후 호출하려면 적재 트랜잭션을 커밋하고 `validateWindow`를 실행한다. 주기 검증은 애플리케이션의 스케줄러에서 동일한 Validator를 호출하면 된다. 라이브러리는 스케줄러를 시작하거나 적재 트랜잭션에 참여하지 않는다.

별도 파일 없이 Kotlin 모델로 구성할 수도 있다.

```kotlin
val snapshot = ConfigSnapshot(
    suites = listOf(
        SuiteSpec(
            id = "row-check",
            dataSource = "metrics",
            dataset = DatasetRef.Relation(
                RelationRef(name = "observations", schema = "analytics")
            ),
            rules = listOf(
                RuleSpec("volume", "row_count_between", mapOf("min" to 1))
            ),
        )
    ),
    hash = "row-check-v1",
)
val source = StaticConfigSource(snapshot)
```

`source`를 Validator의 세 번째 인수로 넣고 `ValidationRequest("row-check")`로 호출한다. `StaticConfigSource`의 hash는 호출자가 관리한다. YAML 소스는 파일 바이트의 SHA-256 해시를 계산한다.

## 3. YAML 구조

```yaml
schemaVersion: 1
suites:
  - id: daily
    dataSource: metrics
    consistency: snapshot
    dataset:
      relation: {schema: analytics, name: observations}
    parameters:
      windowStart: {type: instant}
      windowEnd: {type: instant}
    scope:
      timestampColumn: observed_at
      from: {parameter: windowStart}
      toExclusive: {parameter: windowEnd}
      zone: UTC
    checks:
      - id: volume
        type: row_count_between
        min: 1
      - id: valid-values
        type: values_between
        column: metric_value
        min: 0
        max: 200
```

| 필드 | 필수 / 기본값 | 의미 |
| --- | --- | --- |
| `schemaVersion` | 필수, `1` | 설정 스키마 버전 |
| `suites` | 1개 이상 | 데이터 검증 단위 |
| `id` | 필수 | suite ID (설정 내에서 고유) |
| `dataSource` | 필수 | `DataSourceRegistry`에 등록한 이름 |
| `consistency` | `snapshot` | `snapshot` 또는 `statement` |
| `dataset` | 필수 | `relation`과 `query` 중 하나 |
| `dataset.relation.name` | 필수 | 직접 조회할 테이블/뷰 이름 |
| `dataset.relation.schema` | 선택 | 스키마 또는 MySQL DB 이름 |
| `dataset.relation.catalog` | Trino에서 필수 | Trino에 등록된 카탈로그 이름 |
| `parameters` | 빈 맵 | 호출 시 받을 이름과 타입 |
| `scope` | 선택 | 시간 구간 |
| `checks` | 1개 이상 | 검사 정의 목록 |

MySQL/H2는 `schema.table`을 사용한다. Trino의 구조화된 참조에는 `catalog.schema.table`을 모두 지정하고 실제 식별자의 대소문자를 맞춘다. MySQL InnoDB와 H2 2.3.232 embedded MEMORY/CACHED 테이블의 `snapshot`은 독립적인 검증 트랜잭션에서 수행한다. H2는 검증 중 테이블 객체나 메타데이터 변경을 감지하면 `SCHEMA_CHANGED`를 반환한다. Trino는 구조화된 Iceberg 테이블의 `main` 참조를 해석하고 suite의 테이블 조회를 `FOR VERSION AS OF`로 고정한다. H2 TCP·linked table, 뷰, query dataset, native SQL은 `statement`에서 문장별로 검증한다.

YAML은 1 MiB 이내이며 중복 키, merge key, collection alias 및 지원되지 않는 필드를 거부한다. suite와 check ID는 비어 있으면 안 된다. 규칙별 옵션은 등록된 RuleProvider가 검증한다.

### 파라미터 및 시간 구간

`ValidationRequest.parameters`에는 선언한 모든 이름을 정확히 전달한다. 누락, 추가 파라미터 또는 NULL 값은 오류이다.

| YAML 선언 타입 | 허용하는 Kotlin 값 | 예시 |
| --- | --- | --- |
| `instant` | `Instant`, ISO-8601 문자열 | `"2026-01-01T03:00:00Z"` |
| `string` | `String` | `"alpha"` |
| `integer` | `Byte`, `Short`, `Int`, `Long`, Long 범위의 BigInteger | `100L` |
| `decimal` | `BigDecimal`, 정수형, 숫자 문자열 | `BigDecimal("12.345")` |
| `boolean` | `Boolean` | `true` |
| `date` | `LocalDate`, ISO 날짜 문자열 | `"2026-01-01"` |
| `local_date_time` | `LocalDateTime`, ISO 날짜 시간 문자열 | `"2026-01-01T03:00:00"` |

시간 파라미터는 마이크로초(소수점 6자리) 정밀도까지만 허용한다. 기준 시각은 마이크로초로 절삭된다. 소수의 정확한 값이 중요하므로 Kotlin에서는 decimal 파라미터에 부동소수점 대신 BigDecimal을 전달한다.

`scope.from`과 `scope.toExclusive`는 서로 다른 선언된 instant 파라미터를 참조하며 `from < toExclusive`여야 한다. 일반 데이터 검사는 `timestampColumn >= from AND timestampColumn < toExclusive`로 제한한다. 컬럼 존재 검사는 데이터 구간에 상관없이 메타데이터를 확인한다. 시각 컬럼은 UTC timestamp 또는 UTC로 해석할 수 있는 local date-time을 사용한다. H2의 `TIMESTAMP`와 MySQL의 `DATETIME`은 UTC local date-time으로 취급하고, H2 `TIMESTAMP WITH TIME ZONE`과 MySQL `TIMESTAMP`는 절대 시각으로 취급한다. `values_between` 같은 값 비교에서는 UTC local 컬럼에 `LocalDateTime` 경계를, 절대 시각 컬럼에 `Instant` 경계를 사용한다. scope 경계는 두 컬럼 유형 모두 `Instant`다. 경계는 마이크로초 정밀도까지 허용하며, 이 범위를 초과하는 H2 시각 컬럼은 시간 기반 검사에서 capability 오류를 반환한다. 어댑터는 검증 세션의 시간대를 UTC로 설정하고 완료 후 복원한다. `zone`은 기본 UTC이며 시간 버킷 경계 계산에 사용된다.

파라미터는 scope와 native SQL의 `bind`에 사용한다. 기본 규칙의 `min`, `max`, `values` 등은 YAML의 리터럴 옵션이다. 문자열, Boolean, 숫자는 해당 컬럼 유형과 호환되어야 한다. 날짜/시간 컬럼의 직접 비교 경계에는 Kotlin API에서 `LocalDate`, `LocalDateTime` 또는 `Instant`를 타입에 맞추어 지정한다. YAML의 ISO 날짜 문자열은 기본 규칙의 날짜 타입 경계로 자동 변환되지 않는다.

### 어댑터 기능 범위

| 기능 | MySQL 8.0.43 / 8.4.4 | H2 2.3.232 | Trino 477 + Iceberg REST 1.10.0 |
| --- | --- | --- | --- |
| 구조화된 참조 및 인용 | `schema.table`, 백틱. 이름에 포함된 백틱은 두 번 쓴다. | `schema.table`, 큰따옴표. 이름에 포함된 큰따옴표는 두 번 쓴다. | `catalog.schema.table`, 큰따옴표 |
| 기본 snapshot | 직접 참조하는 InnoDB 테이블 | Embedded `MEMORY`·`CACHED` 테이블과 스키마 변경 감지 | 직접 참조하는 Iceberg 테이블의 현재 `main` snapshot ID 고정 |
| Statement | 테이블, 뷰, opt-in native SELECT | 테이블, 뷰, opt-in native SELECT | 테이블, 뷰, query dataset, opt-in native SELECT의 독립 실행 |
| UTC 로컬 / 절대 시각 | `DATETIME` / `TIMESTAMP`, 최대 소수점 6자리 | `TIMESTAMP` / `TIMESTAMP WITH TIME ZONE`, 최대 소수점 6자리 | `TIMESTAMP` / `TIMESTAMP WITH TIME ZONE`, 최대 소수점 6자리 |
| Deadline | Cooperative JDBC, 강제 정책 요청 시 capability 오류 | Cooperative JDBC, 강제 정책 요청 시 capability 오류 | Cooperative JDBC와 서버 query timeout, 강제 정책 요청 시 capability 오류 |

Trino 읽기 계정에 대상 테이블, `system.metadata.catalogs`, 카탈로그의 `information_schema.tables` 및 해당 Iceberg 테이블의 `$refs`를 조회할 권한을 부여한다. Snapshot 조회에는 versioned SELECT도 허용해야 한다. 쿼리 상태 감시에는 같은 사용자의 쿼리를 볼 수 있는 별도 연결과 `system.runtime.queries` 조회가 필요하다. 여러 테이블의 공통 snapshot, 사용자 지정 branch/tag pin, 여러 connector의 원자적 조회는 지원 범위 밖이다. `statement` 모드는 문장 단위의 consistency를 보고하며, custom SELECT의 범위 조건은 해당 SQL에 작성한다. [Trino 실행 설정과 권한 예제](../../examples/trino-iceberg/README.md)

Trino의 portable `DECIMAL`은 전체 정밀도 38자리, 소수 최대 9자리, 정수부 최대 29자리 범위로 처리한다. Trino 477에서 portable NULL 비율, AVG, rolling, 이전 기간 비교를 실행하려면 coordinator 설정에서 `deprecated.legacy-arithmetic-decimal-operators=true`를 적용한다. 어댑터는 해당 규칙에 필요한 decimal 곱셈 의미를 확인하고, 검증할 수 없는 경우 `UNSUPPORTED_CAPABILITY`를 보고한다. `TIMESTAMP`는 UTC local date-time, `TIMESTAMP WITH TIME ZONE`은 절대 시각으로 해석한다. 마이크로초보다 높은 정밀도의 temporal 타입과 복합형은 해당 타입을 읽는 규칙에서 capability 오류가 발생할 수 있다.

`queryObserver`에 보고되는 physical input bytes는 드라이버의 쿼리 통계다. `TrinoAdapter(maxScanBytes = …)`는 제출 전에 coordinator 세션의 `query_max_scan_physical_bytes`가 요청한 값 이하인지 확인한다. 서버의 분산 스캔 종료는 협력적으로 집행되며 실제 스캔량이 설정값보다 늘어날 수 있다. 설정을 확인할 수 없으면 어댑터가 실행 전 `UNSUPPORTED_CAPABILITY`를 반환한다.

## 4. 공통 규칙 옵션

각 check에 `id`, `type` 및 해당 규칙의 필수 옵션을 작성한다.

| 옵션 | 기본값 | 동작 |
| --- | --- | --- |
| `severity` | `error` | 품질 위반이면 FAIL, `warning`이면 WARN |
| `nullPolicy` | `ignore` | 값/유일성/rolling 규칙의 NULL을 제외한다. `fail`로 위반 처리할 수 있다. |
| `noDataPolicy` | `skip` | 검증할 데이터가 없거나 일부 평가가 불가능하면 SKIPPED (이미 감지된 위반 우선). `fail`이면 severity에 따라 FAIL 또는 WARN |
| `maxFailures` | 생략 | 허용할 위반 수 (0 이상 정수) |
| `maxFailureRatio` | 생략 | 허용할 위반 비율 (0~1). 일부 규칙만 지원 |
| `sampleLimit` | `0` | 실패 표본 최대 개수 (1~20이면 활성화) |
| `sampleColumns` | 빈 배열 | 표본에서 반환할 명시적 컬럼명 |
| `semantics` | `portable` | `native` 선택 시 일부 비교에서 플랫폼 고유 문자열/수치 의미를 사용 |

허용치를 둘 다 생략하면 하나라도 위반 시 실패한다. 지정할 경우 허용치를 **초과**할 때 위반 판정을 한다. 둘 다 지정하면 어느 하나만 초과해도 위반이다. 비율의 분모는 eligibleCount(비교 대상)이며 `0.05`는 5%이다. 비율을 지원하는 내장 규칙은 `not_null`, `values_between`, `values_in_set`, `column_pair_comparison`, `unique`, `compound_unique`, `rolling_mean_deviation`, `previous_period_change`이다.

`nullPolicy`의 적용은 규칙의 성격에 따른다. `not_null`은 NULL 자체를 위반으로 세고, `null_ratio_between`은 NULL을 비율의 분자로 세며, freshness와 bucket은 별도의 결측 조건을 사용한다. SQL 집계는 COUNT/AVG 등의 일반 집계 의미를 따르며 평가 불가능한 집계는 건너뛴다. `noDataPolicy`가 적용되는 SKIPPED와 실제 위반은 구분된다. 빈 테이블이어도 `row_count_between`은 0으로 범위를 검사하고, `freshness`는 자료가 없는 상태를 감지하며, 필수 버킷이 없으면 버킷마다 위반을 센다.

표본은 `not_null`, `values_between`, `values_in_set`, `column_pair_comparison`, `unexpected_rows`에서만 지원한다. 예를 들어 다음 설정은 실제 NULL 행 중 최대 3개의 식별 컬럼만 반환하며 전체 위반 수를 집계한다.

```yaml
- id: missing-metric
  type: not_null
  column: metric_value
  sampleLimit: 3
  sampleColumns: [series_id, observed_at]
```

양수 sampleLimit에 최대 20개의 고유한 컬럼명을 지정하며, sampleLimit이 0이면 sampleColumns도 비워 둔다. 프로젝션에 중복 컬럼명이나 `*`를 사용할 수 없고 순서는 보장되지 않는다. 표본은 명시적으로 필요한 컬럼만 선택한다.

Portable 문자열 비교는 UTF-8 바이트 기준이며 숫자 경계는 DECIMAL(38,9) 범위를 사용한다 (정수부 29자리, 소수부 9자리). 더 큰 정밀도/scale의 DB 컬럼, 고정폭 CHAR 및 지원하지 않는 스칼라 타입은 검사에 따라 거부될 수 있다. 부동소수점 컬럼에는 플랫폼의 근사 계산 특성이 적용된다. 모든 타입 또는 모든 dialect 함수의 호환을 보장하지 않는다.

## 5. 내장 규칙 카탈로그

[전체 실행 예제](./all-rules-h2.yaml)에는 아래 모든 타입의 YAML이 있다. `maxFailures`를 적용할 때 위반의 단위를 참고한다.

| type | 필수 / 선택 옵션 | 검사 및 violations의 단위 |
| --- | --- | --- |
| `column_exists` | `column` | 컬럼명 존재 여부, 미존재하면 1 |
| `required_columns` | `columns` | 필수 컬럼 목록, 누락된 컬럼 수 |
| `row_count_between` | `min` 또는 `max` | 전체 행 수 범위, 벗어나면 1 |
| `grouped_row_count_between` | `groupBy`, `min` 또는 `max` | 존재하는 그룹의 행 수를 검사, 위반 그룹 수 |
| `not_null` | `column` | NULL 행 수 |
| `null_ratio_between` | `column`, `min` 또는 `max` | NULL/전체 행 비율 범위, 벗어나면 1 |
| `values_between` | `column`, `min` 또는 `max`, 선택 `lowerInclusive`/`upperInclusive` | 범위를 벗어난 행 수, 양쪽 경계 포함이 기본 |
| `values_in_set` | `column`, `values` | 집합에 없는 행 수 |
| `column_pair_comparison` | `left`, `right`, `op` | 두 컬럼 관계를 위반한 행 수 |
| `unique` | `column` | 중복 키를 가진 모든 행 수 |
| `compound_unique` | `columns` | 복합 키 중복 행 수 |
| `aggregate_between` | `aggregate`, `min` 또는 `max`, 조건부 `column`, 선택 `groupBy` | 집계값 범위를 벗어난 그룹 수 (그룹 미지정 시 0 또는 1) |
| `freshness` | `column`, `maxAge`, 선택 `futureTolerance` | 최신 시각이 오래되거나 허용 범위 밖의 미래 행이 있으면 1 |
| `required_time_buckets` | `timestampColumn`, `bucket`, suite scope | 기대 시간 버킷 가운데 비어 있는 버킷 수 |
| `rolling_mean_deviation` | `column`, `orderBy`, `previousRows`, `thresholdPercent`; 선택 옵션은 아래 참고 | 과거 평균 기준으로 편차가 임계치 이상인 행 수 |
| `previous_period_change` | `aggregate`, 조건부 `column`, `thresholdPercent`, suite scope; 선택 옵션은 아래 참고 | 직전 기간 집계 대비 변화율의 위반 그룹 수 |
| `unexpected_rows` | `platform`, `effectiveTarget`, `sql`, 선택 `bind`, `scopeApplication` | native SELECT가 반환한 위반 행 수 |

범위 규칙은 `min` 또는 `max` 중 하나 이상을 지정하며 `min <= max`여야 한다. 개수 범위는 0 이상 정수, NULL 비율은 0~1이다. 집합 값은 NULL 없는 동일 유형의 값 1~1000개이다. 컬럼명 목록은 1~64개의 고유 이름이어야 한다. `column_pair_comparison.op`는 `eq` (=), `ne` (≠), `gt` (>), `ge` (≥), `lt` (<), `le` (≤) 중 하나이며 비교 컬럼 타입이 호환되어야 한다.

중복 키가 세 번 나오면 `violations=3`, `duplicateRows=3`, `duplicateGroups=1`, `excessRows=2`이다. 기본 nullPolicy는 NULL이 포함된 키는 제외한다. `fail`로 설정하면 NULL 키 행도 위반이다. 중복 그룹 안의 행을 하나만 남기는 기준으로 계산하려면 `observed.excessRows`를 참고한다.

집계 규칙의 `aggregate`는 `count`, `sum`, `min`, `max`, `avg` 중 하나이다. `count`는 `column` 생략 시 COUNT(*), 지정 시 COUNT(column)이다. 다른 집계에는 컬럼이 필수이며 SUM/AVG는 숫자 컬럼을 사용한다. groupBy를 지정하지 않은 경우 observed.value에 집계값이 제공된다. 그룹별 규칙은 존재하는 그룹만 평가한다. 기대하는 모든 그룹의 존재를 보장하려면 해당 도메인 규칙을 추가로 정의한다.

MySQL과 H2의 snapshot 실행에서는 같은 테이블과 scope에 연속해서 적용되는 호환 규칙을 한 집계 쿼리로 처리할 수 있다. `row_count_between`, `not_null`, `null_ratio_between`, 그룹 없는 `COUNT`와 정확한 숫자 컬럼의 `MIN`·`MAX`·`SUM`·`AVG`가 대상이다. 각 규칙의 판정과 집계값은 개별적으로 보고하며, 같은 DB 쿼리에서 계산한 규칙은 실행 ID를 공유한다. 표본이 필요한 검사, 그룹 집계, native SQL, statement 모드는 개별 쿼리를 사용한다.

## 6. 시계열 검증

### Rolling mean

```yaml
- id: rolling-spike
  type: rolling_mean_deviation
  column: metric_value
  partitionBy: [series_id]
  orderBy: [observed_at]
  previousRows: 24
  minBaselineSamples: 12
  thresholdPercent: 20
  direction: both
  zeroBaselinePolicy: skip
  severity: warning
```

현재 행을 제외하고 바로 앞 `previousRows`개 행의 NULL이 아닌 값으로 평균을 구한다. `previousRows`는 1~100000, `minBaselineSamples`는 1~previousRows이며 기본값은 previousRows이다. `partitionBy`가 없으면 전체 데이터를 한 계열로 처리한다. `orderBy`는 그룹 안에서 NULL 없이 고유해야 하며 시간 scope가 있으면 첫 번째 정렬 컬럼이 scope.timestampColumn과 같아야 한다. 필요하다면 안정적인 추가 키를 지정한다.

scope 이전 자료를 baseline에 활용하지만, scope 안의 행만 평가한다. 24개 **행**을 선택하는 규칙이므로 24시간을 의미하지 않는다. 직전 평균 100, 현재 값 120, thresholdPercent 20이면 정확히 임계치에 걸려 위반이다. 상대 변화를 `100 × (현재 값 − baseline) / |baseline|`로 해석하며 `both`는 절댓값, `above`는 상승, `below`는 하락을 검사한다.

`maxDeviationPercent`는 보고용 관측값이다. Trino에서 정수형 컬럼과 `COUNT`의 변화율은 소수점 12자리까지 표시한다. DECIMAL 연산의 관측값은 엔진의 나눗셈 scale을 따르므로 scale 0에서는 정수 퍼센트로 반올림될 수 있다. 임계치 판정은 비율을 곱셈으로 비교한다.

### Previous period

```yaml
- id: average-change
  type: previous_period_change
  aggregate: avg
  column: metric_value
  groupBy: [series_id]
  thresholdPercent: 20
  direction: below
  missingBaselinePolicy: skip
  zeroBaselinePolicy: absolute
  absoluteTolerance: 10
```

현재 기간 [from, toExclusive)와 같은 **경과 시간**의 직전 기간 [from − (toExclusive − from), from)을 비교한다. 현재 기간의 종료 시각은 referenceTime 이하여야 한다. 그룹을 지정하면 두 기간에 나타나는 그룹을 비교한다. 직전 데이터가 없으면 `missingBaselinePolicy: skip` (기본) 또는 `fail`로 처리하고, 직전에만 존재하는 그룹은 현재 자료가 없는 위반이다.

두 이상 탐지 규칙에서 `thresholdPercent`는 양수, `direction` 기본값은 `both`이다. baseline=0이면 `zeroBaselinePolicy`를 따른다.

| 정책 | 결과 |
| --- | --- |
| `skip` (기본값) | 정의할 수 없는 상대 편차, SKIPPED 대상 |
| `fail` | 위반 |
| `absolute` | 양수 `absoluteTolerance`로 절대 편차를 비교하며 임계치에 도달하면 위반 |

Rolling에서 history가 부족하면 결과의 reason은 `INSUFFICIENT_HISTORY`, 0 baseline을 건너뛰면 `UNDEFINED_BASELINE`이다. 일부만 평가했더라도 검출된 위반은 먼저 판정하며 tolerated violation밖에 없고 건너뛴 데이터가 존재하면 기본 정책상 SKIPPED가 될 수 있다. 데이터 부족도 반드시 실패로 처리하려면 `noDataPolicy: fail`을 추가한다.

### Freshness 및 시간 버킷

```yaml
- id: fresh-data
  type: freshness
  column: observed_at
  maxAge: PT1H
  futureTolerance: PT5M
- id: hourly-coverage
  type: required_time_buckets
  timestampColumn: observed_at
  bucket: hour
```

`maxAge`는 양수 ISO-8601 duration, `futureTolerance`는 0 이상이며 기본값은 PT0S이다 (예: PT15M = 15분). freshness는 scope 내에서 referenceTime 이하인 최신 시각이 referenceTime − maxAge 이상인지 검사한다. 이 시각이 없거나 referenceTime + futureTolerance보다 미래인 값이 있으면 위반이다.

버킷은 `hour`, `day`를 지원하고 scope의 timestampColumn과 일치해야 한다. scope 시작과 끝을 지정한 지역 시간대의 버킷 경계에 맞춘다. 각 `[from, to)` 버킷에는 적어도 한 행이 있어야 한다. `day`는 지역 날짜의 시작부터 다음 날짜의 시작까지이며, `hour`는 시각 경계에서 실제 경과 시간 한 시간씩 진행한다. 예를 들어 `America/New_York`의 봄 전환일은 23개 `hour` 버킷, 가을 전환일은 25개 `hour` 버킷이다. 가을에 반복되는 두 01시는 서로 다른 절대 시각의 버킷으로 평가한다. 최대 512 버킷을 검사할 수 있다.

## 7. 쿼리 데이터셋과 native SQL 규칙

Query dataset은 SELECT의 결과를 데이터셋으로 사용하고 그 위에 일반 규칙을 실행한다. 예제 아래에서 `?`는 `bind`에 적힌 순서대로 실행 파라미터를 바인딩한다.

```yaml
- id: projected-observations
  dataSource: metrics
  consistency: statement
  dataset:
    query:
      platform: h2
      sql: |
        SELECT observed_at, series_id, metric_value FROM analytics.observations
        WHERE observed_at < ?
      bind: [windowEnd]
  parameters:
    windowEnd: {type: instant}
  checks:
    - id: minimum-volume
      type: row_count_between
      min: 1
```

Scope를 추가하면 지원 규칙에서 쿼리 결과의 projection에 시간 필터를 적용한다. Rolling/previous period가 필요한 과거 행도 query가 제공해야 한다. 예를 들어 dataset SELECT가 현재 기간만 가져오도록 제한하면 baseline이 부족할 수 있다.

`unexpected_rows`는 SQL이 반환하는 모든 행을 위반으로 간주한다. 도메인 관계, 여러 컬럼 간 조건 등으로 위반 행을 직접 선택할 수 있다.

```yaml
- id: impossible-bounds
  type: unexpected_rows
  platform: h2
  effectiveTarget: analytics.quality_issues
  scopeApplication: custom
  sql: |
    SELECT series_id, observed_at
    FROM analytics.quality_issues
    WHERE metric_low > metric_high
  sampleLimit: 3
  sampleColumns: [series_id, observed_at]
```

이 규칙의 suite에는 `consistency: statement`가 필요하다. `effectiveTarget`은 결과에 기록할 실제 검사 대상이다. 자동 scope 필터는 없으므로 기간이 필요한 경우 SQL에 직접 조건을 작성하고 `bind`에 선언된 파라미터 이름을 지정한다. [전체 예제](./all-rules-h2.yaml)의 native-rule suite에는 이 바인딩도 포함되어 있다. 실패 표본은 SQL projection으로 반환한 컬럼에서 선택한다.

다음 제한을 지켜야 한다.

- `H2Adapter(dataSource, allowNativeSql = true)` 또는 `MysqlAdapter(dataSource, allowNativeSql = true)`로 해당 소스에서 native SQL을 허용한다. 기본값은 false이다.
- SQL의 플랫폼과 실제 어댑터가 일치하고 물리 테이블/뷰에 필요한 SELECT 권한을 갖춘 독립 데이터 소스를 사용한다. MySQL 드라이버에서는 다중 문장을 비활성화한다.
- SQL은 단일 읽기 전용 SELECT 또는 허용된 SELECT CTE 형태이며 서브쿼리로 감쌀 수 있어야 한다. 100,000자 이내이다. DDL/DML, 세션 변수, 잠금 구문, 주석, 세미콜론, 백슬래시 escape, 달러 기호를 사용하는 구문 및 허용 목록 외 함수는 거부된다. 모든 SELECT 문법을 지원하는 범용 SQL parser가 아니다.
- 바인딩은 SQL의 값 placeholder `?`와 개수 및 순서를 일치시킨다. 이름, 테이블, 컬럼 등의 식별자를 런타임 문자열 치환으로 생성하지 않는다.
- 검증에는 해당 계정의 DB 권한과 어댑터의 읽기 전용 제약이 함께 필요하다. SQL을 작성할 수 있는 신뢰된 설정 작성자에게만 편집 권한을 부여한다.

## 8. 확장 규칙 RuleProvider

`unexpected_rows`만으로 표현하기 어려운 자체 판정 방식을 Kotlin의 `RuleProvider`로 등록할 수 있다. 아래 예시는 threshold보다 큰 행을 집계한다. 실제 H2 동작에 대한 테스트는 [ExternalProviderTest](../../examples/demo-app/src/test/kotlin/io/github/kdataexpectations/demo/ExternalProviderTest.kt)에서 확인할 수 있다.

```kotlin
import io.github.kdataexpectations.core.*
import io.github.kdataexpectations.sql.BuiltInRules

val provider = object : RuleProvider {
    override val type = "high_metric_count"

    override fun validate(rule: RuleSpec) {
        require(rule.options["threshold"] is Number)
    }

    override fun plan(rule: RuleSpec, request: ExecutionRequest): PlanOperation =
        PlanOperation(
            rule, request,
            NativeQueryPlan(
                platform = "h2",
                sql = "SELECT COUNT(*) AS violations FROM readings WHERE metric_value > ?",
                bind = emptyList(),
                effectiveTarget = "public.readings",
                boundValues = listOf(BoundValue(rule.options.getValue("threshold"))),
            ),
        )

    override fun evaluate(rule: RuleSpec, result: QueryResult): RuleOutcome =
        RuleOutcome(
            violations = (result.rows.single().getValue("violations") as Number).toLong()
        )
}
val ruleRegistry = RuleRegistry.of(BuiltInRules.providers() + provider)
```

H2 DataSource에 `public.readings(metric_value INTEGER)` 테이블을 생성하고 SELECT 권한을 부여한다. 예제처럼 소문자 이름을 사용하려면 H2 연결에 `DATABASE_TO_LOWER=TRUE`를 설정한다. 그다음 `H2Adapter(readOnlyDataSource, allowNativeSql = true)`를 `local` 이름으로 등록한다. 아래 설정을 사용하면 threshold만 수정하여 검증 결과를 변경할 수 있다.

```yaml
schemaVersion: 1
suites:
  - id: custom
    dataSource: local
    consistency: statement
    dataset:
      relation: {schema: public, name: readings}
    checks:
      - id: high
        type: high_metric_count
        threshold: 110
```

`NativeQueryPlan.bind` 또는 `boundValues`로 값을 전달한다. Named binding은 현재 요청에 선언된 파라미터를 참조하고 direct binding은 Kotlin 제공자가 값을 전달한다. 두 방식은 동시에 사용할 수 없다. 대부분의 native provider는 SELECT에서 집계 결과를 반환하도록 하고, JDBC 결과는 최대 10,000행, 256컬럼 및 100,000셀로 제한된다. `shape` 기본값은 `ROWS`이며 `METADATA`는 결과 행 없이 컬럼 메타데이터를 반환한다. `validateForSuite`로 suite 차원의 옵션을 검사할 수 있다.

Provider의 `RuleOutcome`에서 실제 위반, 필요한 경우 eligibleCount와 observed, reason, noData 등을 반환한다. 공통 severity와 tolerance는 Validator가 적용한다. 표본 및 분모에 관한 provider의 출력 계약을 준수한다. `planOperations`와 `evaluateOperations`로 다중 작업을 정의할 수 있으며 현재 JDBC 어댑터에서 여러 작업의 검증은 snapshot 모드를 요구한다. Native plan은 statement 모드를 요구하므로 여러 native 작업을 하나의 규칙으로 결합하는 것은 지원되지 않는다.

## 9. Spring Boot 및 EKS 설정 갱신

Spring Boot 애플리케이션은 `expectations-spring-boot:0.2.0` 의존성을 추가한다. `DataPlatformAdapter` bean을 이름과 함께 제공하면 해당 bean 이름을 YAML의 dataSource ID로 등록한다. 내장 RuleProvider들과 애플리케이션이 추가한 RuleProvider bean들은 RuleRegistry에 등록된다. 직접 `DataSourceRegistry` 또는 `RuleRegistry` bean을 제공하면 그 구성을 우선한다.

예를 들어 검증 전용 DataSource를 이미 등록한 호스트에서 다음과 같이 MySQL 어댑터를 제공할 수 있다.

```kotlin
import io.github.kdataexpectations.core.DataPlatformAdapter
import io.github.kdataexpectations.mysql.MysqlAdapter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.beans.factory.annotation.Qualifier
import javax.sql.DataSource

@Configuration(proxyBeanMethods = false)
class ValidationConfiguration {
    @Bean("metrics")
    fun metricsAdapter(
        @Qualifier("validationDataSource") dataSource: DataSource,
    ): DataPlatformAdapter = MysqlAdapter(dataSource)
}
```

`ConfigSource`를 직접 bean으로 제공하거나 아래 속성을 설정하면 자동 구성에서 `YamlFileConfigSource`와 `Validator`를 등록한다.

```yaml
data:
  expectations:
    config:
      path: /etc/data-expectations/expectations.yaml
```

환경 변수 `DATA_EXPECTATIONS_CONFIG_PATH`로 지정할 수도 있다. 호스트는 Validator를 주입 받아 데이터 적재 완료 후 또는 스케줄러에서 호출한다. 데모의 [Spring Bean 구성](../../examples/demo-app/src/main/kotlin/io/github/kdataexpectations/demo/DemoApplication.kt)을 참고한다.

EKS에서 사용할 기본 예제는 [ConfigMap](../../examples/demo-app/eks/configmap-demo.yaml)과 [Deployment](../../examples/demo-app/eks/deployment-demo.yaml)이다. 호스트 애플리케이션 이미지와 DataSource 등록 정보에 맞게 구성한다. Deployment의 ConfigMap은 읽기 전용 **디렉터리** 볼륨으로 mount된다. 파일 단위 `subPath` mount 대신 디렉터리를 mount해야 kubelet이 갱신한 파일을 다시 읽을 수 있다.

설정 변경의 처리 과정은 다음과 같다.

1. 새 YAML 파일을 다음 `validate` 호출에서 읽고 해시, 전체 구문, ID, rule/source 등록, 정적 호환성 및 native SQL 제한을 검사한다.
2. 유효할 경우 새 ConfigSnapshot을 활성화한다. 이미 실행 중인 호출은 시작할 때 읽은 하나의 snapshot으로 검증을 완료한다.
3. 파싱이나 설정 검증에 실패할 경우 마지막 유효 설정에서 검증을 실행한다. 반환 report의 `status=ERROR`, `configStale=true`, `configError`로 설정 오류를 알린다. 최초에 유효한 설정이 없으면 ERROR로 종료한다.
4. 올바른 설정을 다시 제공하면 다음 호출에서 회복된다.

ConfigMap 전파와 실제 파일 교체 시점은 Kubernetes에 따라 달라진다. 재시작 없이 반영되지만 실행 중에 읽은 snapshot 자체는 바뀌지 않는다. DB의 누락 컬럼이나 권한 오류 등은 실행 시점에 발견될 수 있다.

## 10. 결과 해석, 예시 및 실행 정책

`Validator.validate`는 `ValidationReport`를 반환한다. suite status가 가장 큰 실패를 반영한다.

| 상태 | 의미 |
| --- | --- |
| PASS | 허용 범위 내에서 평가 성공 |
| WARN | severity가 warning인 품질 위반 |
| FAIL | severity가 error인 품질 위반 |
| ERROR | 설정, DB, 지원하지 않는 기능, SQL 또는 실행 오류 |
| SKIPPED | 평가에 필요한 데이터 부족 또는 평가 미수행 |

suite 상태 우선순위는 ERROR > FAIL > WARN > SKIPPED > PASS이다. 보고서에는 `runId`, `suiteId`, `sourceId`, `platform`, `platformVersion`, `configHash`, `configVersion`, `configError`, `executionError`, `executionErrorCode`, `startedAt`, `finishedAt`, `referenceTime`, `scope`, `consistency`, `requestedBudget`, `budgetEvidence`, `results`, `statusCounts`가 포함된다. `configStale`는 설정 갱신 오류 상태를 나타낸다.

각 `RuleResult`에는 검사 ID/type, 상태/severity, 위반 수, 전체/대상/평가/건너뛴 개수(`targetCount`, `eligibleCount`, `evaluatedCount`, `skippedCount`), `observed`(측정 지표), `expected`(규칙 옵션), `reason`, `code`, `durationMillis`, `executionId`, `executionIds`, `effectiveTarget`, `scopeApplication` 및 활성화 시 `samples`가 제공된다. 규칙 특성에 따라 일부 count는 null이다.

`invalid` 기본 데모의 rolling 실패 결과는 다음과 같다 (실행 보고서 중 일부 필드만 발췌).

```json
{
  "suiteId": "daily",
  "status": "WARN",
  "platform": "h2",
  "results": [
    {
      "id": "moving-average-deviation",
      "type": "rolling_mean_deviation",
      "severity": "WARNING",
      "status": "WARN",
      "violations": 2,
      "observed": {
        "maxDeviationPercent": 20
      }
    }
  ]
}
```

데모의 각 시나리오 의미는 [결과 fixture](../../examples/fixtures/scenarios/expected-results.csv)와 [수치 fixture](../../examples/fixtures/scenarios/expected-metrics.csv)에서 확인할 수 있다.

| 시나리오 | 예상 결과 |
| --- | --- |
| valid | 모든 suite PASS |
| invalid | rolling WARN (2개 위반), 유일성 및 범위 등 FAIL |
| insufficient-history | rolling SKIPPED (history 부족/0 baseline), 빈 데이터의 필수 조건 FAIL |
| reload | 동일 suite WARN → PASS, 설정 해시 변경 |
| invalid-config | PASS → ERROR(stale) → PASS, 마지막 유효 설정에서 회복 |

데모는 고정 fixture와 실제 결과가 일치하면 정상 종료(0)한다. `--demo.strict=true`이면 PASS 이외 상태가 있을 때 종료 코드 2를 반환하며, 예상하지 못한 실행 실패는 1로 반환된다. 검사 보고서를 별도로 저장할 때 `--demo.report-path=build/report.json`을 지정한다.

실제 호스트는 반환 결과에 맞는 정책을 적용한다. 예를 들어 어떤 경고나 건너뛴 검사도 허용하지 않으려면 다음 메서드를 사용한다.

```kotlin
report.requireSuccessful(allowWarnings = false, allowSkipped = false)
```

`requireSuccessful`은 기본적으로 WARN을 허용하며 SKIPPED를 거부한다. 허용 상태에 포함되지 않는 보고서는 `ValidationFailedException`을 던지며 원본 report를 포함한다.

`ValidationRequest`에 실행 예산을 설정할 수 있다.

```kotlin
import java.time.Duration

val budget = RunBudget(
    timeout = Duration.ofSeconds(120),
    statementTimeout = Duration.ofSeconds(30),
    required = false,
)
```

기본값은 전체 120초, 개별 문장 30초, `required=false`이다. MySQL/H2 JDBC의 실행 예산은 협력적(cooperative) 시간 제한이며 시간 제한 발생 시 실행 결과와 연결 정리 상태를 확인한다. JDBC 드라이버 및 연결 풀에 따라 취소/연결 획득의 실제 시간과 동작이 다를 수 있다. 강제 deadline을 요구하는 `required=true` 요청은 이 JDBC 어댑터들에서 지원하지 않는다. 취소나 세션 복구에 실패한 손상 연결은 풀의 실제 연결을 제거해야 한다. 선택적인 `discardConnection: (Connection) -> Unit` 콜백은 풀에서 물리 연결을 폐기하도록 구현한다. 일반 `close()`로 풀에 돌려보내는 동작은 폐기가 아니다. 기본 abort 또는 호스트 콜백에 의한 폐기를 확인할 수 없으면 RESOURCE_ERROR가 보고되고 정상적인 연결 반환을 피한다. 이 경우 호스트에서 풀 상태를 확인하고 복구한다.

## 참고 자료

- [프로젝트 README](../../README.md)
- [데모 실행 및 프로필](../../examples/demo-app/README.md)
- [Trino 및 Iceberg 실행 예제](../../examples/trino-iceberg/README.md)
- [17개 내장 규칙 및 query dataset 실행 YAML](./all-rules-h2.yaml)
