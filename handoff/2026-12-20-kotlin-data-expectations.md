# Kotlin Data Expectations 연구 및 개발 계획

작성·개정일 2026-12-20 · 개정 3 (다중 플랫폼 및 실행형 예제, 적대적 리뷰 및 독립 검증 반영) · 구현 착수 전

독립 검토 결과는 [검토 기록](./2026-12-20-kotlin-data-expectations-review.md)에 별도 보존한다. 적대적 검토 APPROVED, 독립 검증 PASS.

## 1. 목적과 확정된 요구사항

dbt-expectations와 Great Expectations의 선언적 데이터 품질 검증 모델을 Kotlin/JVM에서 재사용하기 위한 독립 라이브러리를 개발한다. MySQL을 첫 운영 대상, H2를 초기 보조 실행 엔진 및 로컬 실행 대상으로 지원한다. Trino를 통한 Iceberg 검증과 BigQuery를 후속 호환 릴리스로 지원할 수 있도록 공통 규칙·실행 어댑터 계약을 초기부터 설계한다. 공개 API, README, 예제 및 소스는 범용 라이브러리의 목적과 사용법을 중심으로 작성한다.

| 항목 | 결정 |
|---|---|
| 검증 대상 | 각 지원 플랫폼의 테이블, 뷰, 읽기 전용 SELECT 쿼리 결과. 초기 MySQL 및 H2 |
| 후속 플랫폼 | Trino + Iceberg 및 BigQuery. 플랫폼별 구현을 추가 모듈로 공급하고 공통 규칙 계약/결과 형식 유지 |
| 실행형 예제 | 독립 Spring Boot 샘플 앱과 결정적 더미 데이터, 로컬 H2 실행 및 실제 MySQL 통합 테스트. 라이브러리 패키지와 별도 소스·빌드 경계 |
| 실행 시점 | 적재 직후와 주기 점검에서 동일한 API 사용 |
| 결과 처리 | 구조화된 결과 반환, 호출자가 알림과 파이프라인 실패 정책 결정 |
| 규칙 정의 | 외부 YAML을 1차 구성 인터페이스로 제공. Kotlin의 타입 안전한 규칙 모델과 확장 API도 제공 |
| 시계열 | 현재 관측값과 과거 M개 관측값의 평균 대비 N% 편차 등을 탐지. 과거 관측값은 검증 대상 플랫폼 원천 데이터에서 조회 |
| 도메인 확장 | YAML의 사용자 정의 SELECT 실패 쿼리 및 Kotlin 규칙 등록 지원 |
| 초기 호환성 목표 | Java 17+, MySQL 8.0 및 8.4 LTS, H2 2.x native dialect. Kotlin 2.x, Spring Boot 3.x를 초기 후보로 설정 |
| 배포 통합 | 독립 Gradle 빌드 및 Maven artifact. Git submodule로 편입할 때 Gradle composite build 사용 가능 |
| EKS 운영 | 이미지 외부의 YAML 교체를 통해 규칙, 임계치, 대상 및 검사 조건 변경 가능 |

Java/Kotlin/Spring/DB의 실제 서비스 버전, 데이터 크기, 실행 빈도, 쿼리 허용 시간, DB replica 사용 가능성은 아직 미정이다. 최초 구현의 의존성 버전은 호환성 검증 후 고정하고 지원 범위를 명시한다. 로컬 저장소는 아직 커밋 및 구현이 없는 초기 상태다.

v0.1의 완료 범위는 MySQL 및 H2 검증, 공통 플랫폼 SPI, 외부 YAML, 재사용 가능한 시계열 및 확장 규칙, Spring 연결, 결과 API, 실행형 샘플 앱과 테스트다. v0.2 및 v0.3 계획은 Trino/Iceberg 및 BigQuery 어댑터를 실제 데이터 플랫폼에서 검증하는 단계까지 포함한다. 이후 기능 후보는 지표 이력 저장소, 통계적 모델 기반 탐지, 자동 생성 UI, 자체 스케줄러 및 외부 알림 제품별 연동이다. 기존 dbt YAML/Jinja 패키지의 실행 호환성은 별도의 향후 요구가 생기면 검토한다.

## 2. 선행 프로젝트 연구

조사는 공식 문서와 릴리스에 고정한 upstream 소스에 근거한다. 아래 적용 방안은 해당 구조로부터 도출한 설계 제안이다.

### 2.1 dbt 및 dbt-expectations

- dbt Hub와 Metaplane GitHub release 기준 최신 버전은 0.10.10, 선언된 dbt 버전 범위는 >=1.7.0, <3.0.0이다. v2 호환 표시는 2.0.0-preview.183에서 수동 검증된 parse compatibility를 포함한다. [dbt Hub](https://hub.getdbt.com/metaplane/dbt_expectations/0.10.10/), [릴리스](https://github.com/metaplane/dbt-expectations/releases/tag/0.10.10)
- 패키지는 Postgres, Snowflake, BigQuery, DuckDB, Spark(실험), Trino를 지원 대상으로 문서화한다. dbt에는 실험적 커뮤니티 MySQL adapter가 있지만 다른 패키지의 호환성은 제한적으로 확인된다. MySQL에서 기대 검증을 직접 제공하는 것이 이 라이브러리의 명확한 동기다. [0.10.10 지원 목록](https://github.com/metaplane/dbt-expectations/blob/f93478ca00b48347073f6a39217ac18bf6685820/README.md#L36-L43), [dbt MySQL setup](https://docs.getdbt.com/docs/local/connect-data-platform/mysql-setup)
- dbt data test의 기본 계약은 제약을 위반하는 레코드를 SQL SELECT로 반환하고, 실패 행이 0건이면 통과하는 방식이다. generic test는 재사용 가능한 파라미터화된 테스트이고 singular test는 사용자 정의 SQL이다. 기본 failure count와 오류/경고 임계치를 분리하며 결과 artifact도 제공한다. [Data tests](https://docs.getdbt.com/docs/build/data-tests), [Severity](https://docs.getdbt.com/reference/resource-configs/severity), [Run results](https://docs.getdbt.com/reference/artifacts/run-results-json)
- 0.10.10 소스에서 컬럼 범위 규칙은 공통 expression_between에 위임하고, expression_between은 필터·그룹·집계·실패 조건을 구현하는 expression_is_true를 호출한다. adapter.dispatch는 엔진별 SQL 차이를 처리한다. [컬럼 범위 매크로](https://github.com/metaplane/dbt-expectations/blob/f93478ca00b48347073f6a39217ac18bf6685820/macros/schema_tests/column_values_basic/expect_column_values_to_be_between.sql#L1-L19), [범위 primitive](https://github.com/metaplane/dbt-expectations/blob/f93478ca00b48347073f6a39217ac18bf6685820/macros/schema_tests/_generalized/expression_between.sql#L23-L42), [expression primitive](https://github.com/metaplane/dbt-expectations/blob/f93478ca00b48347073f6a39217ac18bf6685820/macros/schema_tests/_generalized/expression_is_true.sql#L12-L55), [dispatch](https://docs.getdbt.com/reference/dbt-jinja-functions/dispatch)

적용 방안은 재사용 가능한 rule type, SQL pushdown, 실패 쿼리 확장 계약, 방언별 쿼리 컴파일이다. 예외 사례는 제품 계약에 명시한다.

| upstream 의미론 | 설계에 미치는 영향 |
|---|---|
| NOT(expression = true)는 SQL NULL을 누락할 수 있음 | NULL을 실패로 볼지 제외할지 규칙별 명시 |
| 복합 uniqueness는 중복 키별 한 행을 반환하며 n_records 포함 | 중복 그룹 수와 실패 행 수를 구별 |
| unique proportion의 분모가 0일 때 1을 반환 | 관측 대상 없음은 명시적인 상태로 보고 |
| freshness는 미래 시각을 제외한 MAX를 사용 | 미래값 자체의 이상 탐지와 freshness 기준을 정의 |
| 집계 SQL은 실제 존재하는 group만 생성 | 예상 그룹/날짜 누락은 기대 집합과 비교해야 포착 |

[복합 유일성](https://github.com/metaplane/dbt-expectations/blob/f93478ca00b48347073f6a39217ac18bf6685820/macros/schema_tests/multi-column/expect_compound_columns_to_be_unique.sql#L36-L56), [고유값 비율](https://github.com/metaplane/dbt-expectations/blob/f93478ca00b48347073f6a39217ac18bf6685820/macros/schema_tests/aggregate_functions/expect_column_proportion_of_unique_values_to_be_between.sql#L8-L21), [freshness](https://github.com/metaplane/dbt-expectations/blob/f93478ca00b48347073f6a39217ac18bf6685820/macros/schema_tests/table_shape/expect_row_values_to_have_recent_data.sql#L15-L38)

### 2.2 Great Expectations (GX Core)

| GX 개념 | 적용 설계 |
|---|---|
| Expectation | 불변 규칙 정의와 성공 조건 |
| Expectation Suite | 재사용 가능한 규칙 묶음 |
| Data Asset / Batch | 논리 대상과 실제 검사 범위, 파티션, 실행 기준시각 |
| Validation Definition | 대상과 suite를 연결하는 실행 계획 |
| Metric Provider / Execution Engine | 측정에 필요한 SQL을 실행하고 판정 로직과 분리 |
| Validation Result | 관측값, 기대값, 실패 수, 세부 오류, 제한된 진단 정보 |
| Checkpoint / Action | 검증 이후 알림 및 정책 적용은 호출자와 통합 |

[GX 개요](https://docs.greatexpectations.io/docs/core/introduction/gx_overview/), [Validation Definition](https://docs.greatexpectations.io/docs/core/run_validations/create_a_validation_definition/), [Checkpoint](https://docs.greatexpectations.io/docs/core/trigger_actions_based_on_results/run_a_checkpoint/)

GX 1.25.0 구현에서 Expectation은 대상 및 성공 조건, Metric 의존성을 정의하고 계산된 Metric을 받아 판정한다. SQL 엔진은 동일 대상의 집계를 한 쿼리로 묶을 수 있다. 결과 형식은 실패 기록의 개수와 상세도를 제어하며, 사용자 정의 SQL로 위반 행을 반환하는 규칙도 지원한다. 초기 구현은 작은 정적 실행 계획을 사용하고 실제 측정된 중복 쿼리에 대해 최적화를 확장한다. [Expectation 구현](https://github.com/fivetran/great_expectations/blob/f24de74468d697a8ca074fe9e91e0661c4cd89a2/great_expectations/expectations/expectation.py#L362-L381), [SQL 집계 묶음](https://github.com/fivetran/great_expectations/blob/f24de74468d697a8ca074fe9e91e0661c4cd89a2/great_expectations/execution_engine/sqlalchemy_execution_engine.py#L1050-L1122), [Result format](https://docs.greatexpectations.io/docs/core/trigger_actions_based_on_results/choose_a_result_format/), [Custom SQL expectation](https://docs.greatexpectations.io/docs/core/customize_expectations/use_sql_to_define_a_custom_expectation/)

GX의 현재 호환성 문서는 MySQL을 과거 실행 사례가 있으나 지속 호환성을 보장하지 않는 데이터 소스로 분류한다. [GX compatibility](https://docs.greatexpectations.io/docs/help/compatibility_reference/)

### 2.3 JVM 및 SQL 기반 검증 사례

- Amazon Deequ는 Spark DataFrame에서 Check/Analyzer/Metric/Constraint 모델을 사용하고 여러 Analyzer의 스캔을 공유한다. 지표 저장소에서 실행 시각과 태그로 이력을 식별하는 구조도 제공한다. Kotlin/JDBC 환경에 적용할 개념은 측정/판정 분리, 동일 대상의 집계 재사용 및 결과 식별자다. [Deequ README](https://github.com/awslabs/deequ), [Key concepts](https://github.com/awslabs/deequ/blob/master/docs/key-concepts.md)
- Soda v3는 데이터소스와 YAML checks를 scan으로 묶고 DB에서 SQL을 실행한다. v3 MySQL 연결 문서가 존재한다. 현재 Core v4의 MySQL 지원은 확인되지 않았으므로 v3 구조를 참고한다. [Scan](https://docs.soda.io/soda-v3/run-a-scan), [MySQL 연결](https://docs.soda.io/soda-v3/data-source-reference/connect-mysql), [Core repo](https://github.com/sodadata/soda-core)

### 2.4 비교한 구현 접근

| 접근법 | 장점 | 비용 및 고려사항 |
|---|---|---|
| dbt-mysql을 외부 프로세스로 실행 | 기존 매크로 재활용 가능 | 패키지 호환성 불확실, Python/dbt 런타임 및 프로세스 통합 |
| JVM 내 범용 Metric 그래프 엔진 | 복잡한 규칙 최적화에 유리 | 첫 버전의 추상화와 의존성 증가 |
| Kotlin 규칙 모델 + YAML + 플랫폼별 SQL 컴파일/실행 | 서비스 통합, SQL pushdown, 설정 변경, MySQL/H2에서 검증된 규칙 재사용 및 후속 SQL 엔진 확장 | 명시적인 어댑터 계약, 방언·실행·의미론별 통합 테스트 필요 |

세 번째 방식을 선택한다. dbt의 실패 행 계약과 GX/Deequ의 측정·판정 모델을 결합한다. JDBC 계열에는 Java standard JDBC와 외부 DataSource를 사용하고 BigQuery에는 플랫폼의 Java client를 사용한다. 기존 프로젝트 소스는 설계 참고로 활용한다. upstream dbt-expectations는 Apache-2.0이며, 코드 재사용 시 해당 라이선스 및 저작권 고지를 확인한다. [LICENSE](https://github.com/metaplane/dbt-expectations/blob/0.10.10/LICENSE)

### 2.5 지원 예정 데이터 플랫폼의 구조 차이

| 플랫폼 | 데이터 접근/식별 | 실행 및 일관성 | 설계에 반영할 차이 |
|---|---|---|---|
| MySQL 8.0/8.4 | JDBC, database.table | InnoDB RR + 읽기 전용 connection, 결정적 SELECT | backtick, DECIMAL, 세션 zone, 날짜 함수, 스냅샷 |
| H2 2.x | Embedded/in-memory JDBC, schema.table | 지원 isolation을 실제 fixture로 확인 | ANSI 계열 인용, 대소문자, null/collation/시간 타입, read-only/timeout 차이 |
| Trino + Iceberg | Trino JDBC, catalog.schema.table | coordinator query, Iceberg 테이블별 snapshot ID와 time travel | JDBC 공통층 위에 Trino renderer/query 제어; snapshot pin 가능 여부는 관계별 평가 |
| BigQuery | Java BigQuery client, project.dataset.table | 데이터 지역(location)을 가진 독립 query job 및 결과 | GoogleSQL, query parameter, job id/cancel, 데이터 스캔 비용, time travel/별도 일관성 |

- H2는 in-memory/embedded 모드, SQL window function과 JDBC를 지원한다. compatibility mode는 일부 동작만 흉내 내므로 H2 native dialect를 구현한다. 실제 MySQL에서 별도 통합 테스트를 수행한다. [H2 features](https://www.h2database.com/html/features.html), [H2 JDBC Connection](https://www.h2database.com/javadoc/org/h2/jdbc/JdbcConnection.html)
- Trino JDBC는 HTTP(S)를 통해 coordinator와 연결하며 URL/metadata에 catalog와 schema가 있다. Iceberg는 테이블 snapshot 식별자와 time travel을 제공한다. Iceberg 형식과 쿼리 엔진을 구별하고 Trino를 실행 플랫폼으로 모델링한다. [Trino JDBC](https://trino.io/docs/current/client/jdbc.html), [Trino Iceberg connector](https://trino.io/docs/current/connector/iceberg.html)
- BigQuery는 Java client로 QueryJobConfiguration 및 job을 생성·조회할 수 있다. 독립 query job, 프로젝트/지역과 bytes billed 관리가 JDBC connection 수명과 다른 실행 모델을 만든다. [BigQuery client libraries](https://docs.cloud.google.com/bigquery/docs/reference/libraries), [Manage jobs](https://docs.cloud.google.com/bigquery/docs/managing-jobs)

따라서 초기 설계에서 **규칙의 논리 계획, 플랫폼별 SQL 렌더링, 플랫폼별 실행 및 결과 디코딩**의 경계를 둔다. 단순 SQL 문법 차이와 실행 방식·권한·일관성 차이를 각각 검증할 수 있도록 한다. H2는 v0.1에서 이 경계를 증명하는 실제 두 번째 어댑터다.

## 3. 아키텍처와 모듈 경계

```mermaid
flowchart LR
    Y[외부 YAML] --> C[Config loader / validator]
    K[Kotlin RuleProvider] --> C
    C --> S[불변 Expectation Suite]
    H[호스트 / 샘플 앱] --> V[Validator]
    S --> V
    V --> P[논리 RulePlan + 판정]
    V --> G[DataSource Registry]
    P --> A[DataPlatformAdapter]
    G --> A
    A --> M[MySQL adapter]
    A --> H2[H2 adapter]
    A --> T[Trino adapter]
    A --> B[BigQuery adapter]
    M --> J[JDBC 실행]
    H2 --> J
    T --> J
    J --> D[(SQL 데이터 플랫폼)]
    B --> Q[BigQuery query job]
    Q --> BQ[(BigQuery)]
    A --> E[정규화된 Metric / Failure 결과]
    E --> R[Validation report]
    R --> H
```

| Gradle 모듈(예정) | 책임 및 의존 방향 |
|---|---|
| `expectations-core` | DatasetRef, scope, RuleSpec, suite, 공통 RuleProvider와 판정, 엔진 중립적 논리 계획·어댑터 실행 SPI·정규화 결과. Kotlin/JDK |
| `expectations-sql` | 공통 SQL plan compiler 및 SqlDialect의 최소 확장 계약. core에 의존 |
| `expectations-jdbc` | JDBC 자원관리, bind, result decoding 등 공통 지원 구현. 플랫폼별 transaction/timeout 전략은 어댑터 주입. sql/core 의존 |
| `expectations-mysql` | MySQL dialect, metadata, 독립 snapshot 실행, MySQL 특화 계획. jdbc/sql/core 의존. v0.1 |
| `expectations-h2` | H2 native dialect, metadata, H2 실행/타입 처리. jdbc/sql/core 의존. v0.1 |
| `expectations-trino` | Trino JDBC, Iceberg metadata/snapshot, Trino dialect, query 실행 제어. jdbc/sql/core 의존. v0.2 |
| `expectations-bigquery` | GoogleSQL dialect, BigQuery Java client/job, typed result, 비용·취소 정책. sql/core 의존. v0.3 |
| `expectations-yaml` | 버전 있는 YAML schema, parser-neutral rule spec, 구성 스냅샷. core 의존 |
| `expectations-spring-boot` | Boot properties, Validator/registry/설정 등 공통 연결. core/yaml 의존. 각 플랫폼 어댑터 등록은 해당 artifact와 호스트 bean 사용 |
| `testkit` | 공통 논리 fixture, adapter conformance assertions, schema/테스트 자원. 테스트 전용; 외부 발행 대상 제외 |
| `examples:demo-app` | 실행 가능한 Spring Boot 콘솔 앱, H2 기본, MySQL 로컬 demo profile, 더미 데이터/외부 YAML. Library artifact와 별도 모듈 |

소비 서비스는 core/yaml/Spring 통합과 사용할 어댑터만 선택한다. BigQuery client, Trino 및 H2 driver는 MySQL 소비자의 runtime classpath에 자동 추가되지 않는다. 플랫폼 구현 세부, Spring 타입, YAML parser/driver/native SDK 타입은 core 공개 계약에 포함하지 않는다. 각 adapter 내부의 생성 함수 또는 adapter 전용 factory가 DataSource 혹은 vendor client를 받는다. Git submodule이나 Maven artifact에서도 동일한 모듈 좌표를 사용한다. v0.1에서 H2와 MySQL을 통해 계약을 실제 검증하고 Trino·BigQuery 구현에 필요한 세부 capability는 확장한다.

### 3.1 주요 타입과 플랫폼 확장 계약

- `DataSourceId` — YAML이 참조할 논리 데이터 소스 id. 호스트가 `DataPlatformAdapter` 인스턴스 및 연결 자격을 명시적으로 등록한다. adapter id(예: mysql, h2, trino, bigquery)·version·capabilities를 명시하고 같은 id 중복 등록 및 없는 source를 거부한다. raw client/URL/자격 정보는 규칙 YAML에 저장하지 않는다.
- `DatasetRef` — `sourceId` + 구조화된 `RelationRef(catalog?, schema?, name)` 또는 플랫폼 지정 `QueryRef`. MySQL의 database는 schema, H2 schema는 schema, Trino catalog/schema, BigQuery project/dataset은 catalog/schema로 매핑한다. 플랫폼별 필요 구성 요소/식별자 case 및 escaping을 validate한다. 컬럼 label 중복 및 불명확한 식별자는 오류 처리. suite는 한 source에서 실행하며 cross-platform join/일관성 보장은 초기 범위에서 제외한다.
- `ExpectationSpec` — 안정적 id, rule type, parser-neutral config, scope, severity, 허용치, NULL/no-data 정책. `ExpectationSuite`는 순서 있는 규칙 집합과 대상, `ValidationRequest`는 suite id, 런타임 파라미터, reference time, zone, correlation/run id, 일관성/예산 정책을 갖는다.
- `RuleProvider` — type 이름, parser-neutral config schema/validation, 논리 `RulePlan` 생성·판정. 기본 및 외부 provider는 같은 인터페이스를 구현한다. CLI/Boot/YAML이 동일 registry 사용. 동일 type의 플랫폼별 구현이 필요한 사용자 규칙은 adapter id에 대응하는 plan/compiler hook을 명시적으로 등록한다.
- `RulePlan` — 데이터셋, 필터, projection, metric aggregation, grouped check, failure rows, metadata, P0 window/period 연산 및 typed parameters. 실제 P0 쿼리를 표현하는 작은 노드 집합으로 제한한다. 공통 DSL rule을 각 adapter에 복사하지 않고 표현 의미를 재사용한다. 복잡한 규칙은 연산 node 확장 또는 명시적 `NativeQueryPlan(adapterId, sql, bindings)`으로 구현하고 지원 플랫폼을 선언한다.
- `SqlDialect` / `PlanCompiler` — 논리 plan을 대상 SQL 텍스트와 bind parameter, 기대 결과 shape로 컴파일. 인용 방식, 날짜·시간·window·cast·NULL-safe 표현식, aggregate/sample 제한, snapshot 표현 등을 처리한다. 보편 SQL compiler를 재사용하고 방언 차이만 각 모듈에 둔다. 지원되지 않는 node/capability는 query 실행 전 오류.
- `DataPlatformAdapter` — metadata(resolve schema/capability), compile plan, open validation context(session/connection/job context), execute(compiled query), close/cancel, result decode를 제공한다. 실제 SQL 실행을 JDBC 전제 없이 표현하며 내부 connection 또는 BigQuery job handle 소유권을 플랫폼 내부에 둔다. 읽기 전용/인증/예산 정책도 해당 adapter와 source 등록 시 적용한다.
- `MetricResult` / `BoundValue` — null, boolean, string, exact integer/Decimal, approximate numeric, date, local date-time, Instant 등 명시적 타입 및 상태. schema metadata는 normalized type + native type 이름·precision/scale을 포함하고 미지원 complex type은 규칙별 capability error. SQL/JDBC/BigQuery 특이 타입의 Kotlin 변환을 adapter 내부에서 수행. row/metric/sample의 크기를 제한한다.
- `ValidationReport` — run id, suite id, config hash/version, sourceId/platform/version, 대상과 실제 범위, effective consistency mode 및 snapshot refs(해당 시), 시작/완료시각, 규칙별 status/severity, 관측/기대값, 단위, 실패 건수/비율, evaluated/target/skipped count 또는 해당 없음, scopeApplication(AUTO/CUSTOM), bounded diagnosis, 오류 분류, query id/job id·시간·스캔 비용(지원 시). 샘플은 opt-in 및 projection 제한.
- `Validator.validate(request)` — 구성 스냅샷을 고정하고 registry에서 source 선택, capability 검사, context 획득, plan 실행 및 결과 판정을 완료한 뒤 report 반환. 어댑터가 지원한다고 선언한 범위만 실행하고 테스트를 공유한다.

의존성 방향은 core ← sql ← adapter 또는 jdbc adapter이며 core가 실제 엔진 구현을 참조하는 분기 코드를 갖지 않는다. adapter-specific SQL API는 해당 모듈 또는 명시한 NativeQueryPlan/registry extension에 한정한다. 새 adapter 모듈 하나와 registry 등록을 통해 기존 규칙을 사용할 수 있는지 공통 adapter contract 테스트로 검증한다. 지원 여부는 platform + target kind + rule type/feature + consistency 조합에서 판정한다. 예를 들어 window frame·metadata·decimal type·snapshot pin·raw query shape·budget을 capability로 모델링한다. 정해진 capability가 충족되지 않으면 ERROR/UNSUPPORTED_CAPABILITY 또는 ERROR/UNSUPPORTED_CONSISTENCY를 반환한다. 사전 metadata/capability 조회는 허용하되 실제 검증 데이터 쿼리는 실행하지 않는다.

RuleViolation과 QueryError는 별도 상태다. 정규 상태는 PASS, WARN, FAIL, ERROR, SKIPPED이며 severity=warning인 데이터 위반은 WARN, severity=error인 위반은 FAIL이다. SQL/접속/job/타임아웃/권한/설정 오류는 ERROR다. SKIPPED는 빈 검사 대상 또는 이력 부족과 정책 사유를 포함한다. 미검증 상태를 성공으로 보고하지 않는다.

Suite 결과에는 status별 count와 전체 상태를 포함한다. ERROR > FAIL > WARN > SKIPPED > PASS 순으로 명시적으로 집계한다. 개별 query 실패 이후에도 context가 유효하면 독립 규칙을 실행한다. context 실패나 deadline 소진 시 이미 완료된 결과를 보존하고 실행하지 못한 규칙은 SKIPPED와 사유를 남긴다. 전체 상태에는 해당 실행 오류가 포함된다. 호출자는 보고서 기반 실패 여부를 명시적으로 결정한다. `requireSuccessful(...)` 편의 API는 호출될 때만 예외를 일으키고 전체 상태뿐 아니라 규칙별 상태 및 부분평가 사유를 기준으로 WARN/SKIPPED 허용 정책을 평가한다. 일반 validate는 데이터 규칙 위반을 예외로 던지지 않는다. 실패한 설정과 실행 중 오류는 보고서로 표현하며 JVM fatal error 및 호출 취소는 정상 취소 규약에 따라 전달한다.

#### 최소 실행 SPI와 계획/결과 계약

다음은 프로덕션 코드 작성 전에 스파이크에서 확인할 API 형태다. 실제 Kotlin 타입 및 함수명은 구현 전에 고정한다.

```kotlin
interface DataPlatformAdapter {
    val descriptor: AdapterDescriptor
    fun preflight(dataset: DatasetRef, requirements: PlanRequirements,
                  budget: RunBudget): TargetCapabilities
    fun open(request: ExecutionRequest, capabilities: TargetCapabilities): RunContext
}

interface RunContext : AutoCloseable {
    val consistency: ConsistencyEvidence
    fun compile(operation: PlanOperation): CompiledPlan
    fun start(query: CompiledPlan, budget: RemainingBudget): ExecutionHandle
}

interface ExecutionHandle : AutoCloseable {
    val executionId: ExecutionId
    fun awaitOutcome(budget: RemainingBudget): ExecutionOutcome
    fun requestCancel(): CancelRequestResult
    fun terminalStatus(): TerminalStatus
}
```

- `CompiledPlan`은 adapter id, 안전하게 생성된 query 또는 metadata operation, 순서/이름 및 타입이 명시된 `BoundValue`, 기대 `ResultShape`, 원래 plan id를 갖는다. portable rule provider는 SQL 문자열을 생성할 필요가 없다. native SQL은 별도 opt-in gate를 통과한 plan만 허용한다.
- `ResultShape`는 Metadata, Scalar(정확히 한 행/정해진 필드), GroupedMetrics(그룹 키 및 metric schema), FailureSummary(총 실패 단위·수, 선택 sample shape)를 명시한다. grouped/샘플 결과 및 시간 bucket에 수량 상한을 둔다. 상한 초과·예상 cardinality/field/type 불일치·overflow는 ERROR이며 일부 결과를 전체 검증으로 표시하지 않는다.
- `RulePlan`은 유한한 순서의 operation과 필요한 typed result를 정의한다. 각 단계의 precondition 및 오류 처리 정의가 있어 예를 들어 rolling은 relation metadata → order key 중복/NULL 검사 → baseline/편차 집계 → 필요시 count/sample을 처리한다. 실패한 precondition은 후속 operation 실행을 차단한다. 결과의 정확성에 영향을 미치는 데이터 precondition과 metric 계산은 동일 pinned snapshot 또는 하나의 statement 내 불변 결과에서 평가한다. 예를 들어 statement 모드 rolling의 order-key duplicate/NULL 확인과 baseline/편차는 하나의 논리 operation으로 compile한다. 별도 조회의 precheck 통과 결과를 재사용하지 않으며 결합을 보장하지 못하는 adapter/target은 UNSUPPORTED_CAPABILITY 오류로 처리한다. 평가기는 순수 함수로 결과를 해석한다.
- JDBC adapter의 handle은 Statement와 취소/종료 상태를 내부에 두고, BigQuery handle은 안정적인 job id와 비동기 상태를 내부에 둔다. `start` 또는 `awaitOutcome`의 내부 RPC/connection 대기에 run deadline을 적용한다. 취소 요청 결과 및 실제 terminal 상태를 별도로 표현하며 close는 항상 자원 정리를 시도한다. native ResultSet/Connection/Job 객체를 반환하지 않는다.
- v0.1은 호스트의 Validator / Suite / Result / YAML v1 사용 계약을 유지하고 공개 adapter SPI는 0.x 단계의 명시적 실험적 확장 API로 버전을 갖는다. v0.2/v0.3의 conformance로 SPI를 발전시키며 호스트 사용 API에 대한 변경을 최소화하고 변경 시 migration과 기존 adapter 회귀를 제공한다.
- 구현 전 단계 0 게이트에서 MySQL/H2의 공통 rowCount 및 rolling plan과 독립적인 비-JDBC async fake adapter를 스파이크하여 multi-operation, typed parameters/result, snapshot/cancel/unknown state, 오류 및 외부 provider를 테스트한다. 새 adapter artifact를 별도 소비 fixture에 추가하면서 core 기존 엔진 switch 또는 vendor import를 수정할 필요가 없는지 확인한다.

### 3.1.1 새 플랫폼 어댑터 구현 순서

1. adapter id/version, 의존 라이브러리와 factory, relation qualification, bind/result type 및 metadata 계약 작성.
2. 공통 RulePlan node별 compile 지원 및 feature capability 등록. native SQL 전용 영역 선언.
3. 실행 context 라이프사이클(일관성 모드, session/job, timeout/cancel, 권한·예산), 결과 decoder 구현.
4. testkit의 공통 semantics/conformance suite 실행 후 엔진 고유 fixture로 SQL 차이·실행 오류·리소스 회수·일관성 테스트 수행. 지원 범위 문서/버전 매트릭스에 검증 결과 등록.
5. 독립소비 프로젝트에서 신규 adapter dependency만 추가하고 source 등록, 동일 core/YAML/public Validator 호출로 실행. adapter 추가 과정에서 공통 계약이 수정될 경우 기존 MySQL/H2 회귀와 API 호환성을 별도 검증.

### 3.1.2 일관성 계약

- 기본 `consistency: snapshot`은 지원 가능한 대상의 테이블 버전/스냅샷을 한 run에서 고정하도록 요구한다. MySQL InnoDB transaction snapshot, H2 snapshot isolation, Iceberg의 고정 snapshot id, BigQuery의 지원 대상 time travel 등 각 엔진이 제공하는 동작에서 보장 범위를 확인한다. 테이블별 snapshot set은 각 테이블의 고정된 버전 집합으로 표현하며 전 테이블의 원자적 동일 시점 보장과 구분한다. capability 협상에서 충족할 수 없으면 명시적 ERROR.
- `consistency: statement`는 운영자가 명시적으로 독립 statement/job의 일관성을 허용하는 모드다. rule 간 snapshot이 다를 수 있으며 report에 모드와 가능한 read/version evidence를 기록한다. exact failure count와 sampled rows가 모두 필요한 경우 결정적인 동일 statement 결과로 집계 및 제한 샘플을 반환하는 구현을 요구한다. 지원하지 않으면 sample 요청을 capability error로 처리한다(기본 샘플 비활성). 동일 snapshot 또는 동일 statement의 일관성 계약은 count/sample뿐 아니라 rolling의 order key uniqueness/NULL precheck 등 판정에 영향을 주는 모든 데이터 precondition에도 적용한다. statement mode에서 direct table과 view/QueryRef에 동시 insert/delete를 발생시켜 precheck와 metric 불일치가 PASS로 누락되지 않는지 검증한다. 여러 statement의 일치 보장을 주장하지 않는다.
- v0.1의 snapshot 모드는 metadata로 native base table 및 지원 storage engine을 확인한 직접 relation에 한정하고 compiler가 생성하는 결정적인 non-locking SELECT만 실행한다. MySQL/H2 모든 임의 view, opaque QueryRef 및 custom NativeQueryPlan은 명시적 statement 모드로 지원한다. 다른 모드의 요청은 ERROR/UNSUPPORTED_CONSISTENCY. 후속 플랫폼도 structured relation target의 명시적 pin부터 지원한다. view·raw SQL snapshot 지원 확대는 참조 relation 전체 및 storage/버전/결정성 계약을 검증할 수 있을 때 별도 capability로 추가한다. mixed-engine, concurrent DDL/schema drift, locking query, 비결정적 view fixture를 검증한다. 실행 도중 schema drift/snapshot 실패를 성공으로 판정하지 않는다.
- schema 검사도 실제 검사하는 대상/버전과 일치하는 schema를 얻을 수 있는지 capability에 포함한다. report의 consistency 근거 및 대상 스키마 시점을 보존한다. 시간 travel retention, connector 제한, snapshot expire 및 query 재시도에서 명시된 버전을 보존할 수 없으면 ERROR.

### 3.2 YAML 우선 API 초안

실제 v1 configuration schema는 구현 전 계약 테스트로 확정한다. 아래는 범용 데이터셋 예제다.

```yaml
schemaVersion: 1
suites:
  - id: daily-metrics
    dataSource: metrics
    consistency: statement
    dataset:
      relation:
        schema: analytics
        name: daily_metrics
    parameters:
      windowStart: { type: instant }
      windowEnd: { type: instant }
    scope:
      timestampColumn: observed_at
      from: { parameter: windowStart }
      toExclusive: { parameter: windowEnd }
      zone: UTC
    checks:
      - id: minimum-rows
        type: row_count_between
        min: 1
      - id: unique-observation
        type: compound_unique
        columns: [series_id, observed_at]
      - id: timely-data
        type: freshness
        column: observed_at
        maxAge: PT15M
      - id: moving-average-deviation
        type: rolling_mean_deviation
        column: metric_value
        partitionBy: [series_id]
        orderBy: [observed_at]
        previousRows: 24
        minBaselineSamples: 24
        thresholdPercent: 20
        direction: both
        severity: warning
      - id: domain-invalid
        type: unexpected_rows
        platform: mysql
        effectiveTarget: analytics.daily_metrics
        scopeApplication: custom
        sql: |
          SELECT series_id, observed_at
          FROM analytics.daily_metrics
          WHERE observed_at >= ? AND observed_at < ?
            AND (metric_low > metric_high OR metric_value < metric_low
                 OR metric_value > metric_high)
        bind: [windowStart, windowEnd]
        severity: error
```

쿼리 데이터셋은 `dataset.query.platform`, `sql`과 `bind`로 설정한다. `dataSource: metrics`는 호스트 registry에 등록된 논리 id이며, 공통 규칙을 H2/Trino/BigQuery에서 사용할 경우 대상 relation의 namespace를 실제 플랫폼에 맞춰 설정한다. 사용자 native SQL은 작성한 platform을 명시하고 다른 플랫폼으로 전환 시 해당 SQL 변형을 명시적으로 제공한다. 라이브러리는 임의 사용자 SQL의 방언을 자동 변환하지 않는다. 위 예제의 statement 모드는 플랫폼별 custom SELECT 동작을 재현하기 위한 명시적 선택이며 일반 table suite에는 기본 snapshot 모드를 사용할 수 있다. 입력 SQL은 운영자가 승인한 단일 읽기용 SELECT이며 바인딩 순서와 파라미터 타입을 검증한다. 사용자 정의 실패 SELECT는 자체 대상과 범위를 명시한다. 보고서에 scopeApplication=CUSTOM과 SQL rule id 및 운영자가 부여한 effectiveTarget 이름을 기록한다. 표준 규칙의 검사 범위가 자동 상속되지 않는다는 사실을 설정 스키마와 문서에서 드러낸다. 표준 규칙은 dataset과 scope를 자동 적용하고, custom SQL은 SELECT가 표현한 범위와 실패 의미를 따른다.

```kotlin
// API 형태 예시. 실제 구현 시 이름과 서명 확정.
val sources = DataSourceRegistry.of("metrics" to MysqlAdapter.create(dataSource))
val validator = Validator.create(sources, ruleRegistry, configSource)
val report = validator.validate(
    ValidationRequest(
        suiteId = "daily-metrics",
        parameters = mapOf("windowStart" to from, "windowEnd" to until),
        referenceTime = clock.instant()
    )
)
reportHandler.handle(report)
// 호출 서비스의 선택에 따라 report.requireSuccessful(...)
```

Kotlin에서 프로그램 방식으로 suite 구성이나 custom RuleProvider 등록도 가능하다. 최초 개발 변경 이후 YAML만 수정해서 기존 rule type의 신규 인스턴스, SQL 규칙, threshold, filter, 검사 대상과 severity를 설정할 수 있다. 신규 Kotlin 알고리즘 배포는 새로운 바이너리가 필요하다.

### 3.3 EKS 외부 설정과 변경 계약

- 규칙 파일은 예를 들어 `/etc/data-expectations/expectations.yaml`에 읽기 전용 ConfigMap volume의 한 파일로 마운트한다. `DATA_EXPECTATIONS_CONFIG_PATH` 환경변수는 파일 위치를 정한다. YAML 전체를 환경변수로 전달하는 방식도 구성 시작 시 읽도록 지원할 수 있으나, Kubernetes 환경변수 내용이 바뀌면 Pod 교체가 필요하다. Volume 파일은 전파 지연 후 새 내용으로 교체되므로 파일 방식이 기본이다. 파일 단위 subPath 마운트는 업데이트가 자동 반영되지 않으므로 디렉터리 마운트를 사용한다. [Kubernetes ConfigMaps](https://kubernetes.io/docs/concepts/configuration/configmap/), [변경 전파 튜토리얼](https://kubernetes.io/docs/tutorials/configuration/updating-configuration-via-a-configmap/)
- 기본 갱신 방식은 검증 호출 시작 시 파일을 한 번 읽고 content hash 비교. 달라진 경우 파싱, 전체 스키마 검증, rule type/parameter, source 등록 존재 여부, native SQL opt-in 및 platform 일치, security gate, 정적으로 판정할 수 있는 기능/일관성 capability를 전부 검증한 뒤 새 불변 스냅샷으로 원자적으로 교체한다. 실제 DB schema/권한/직전 요청의 runtime parameter/실행 가능한 동적 capability 검사는 해당 검증 run의 오류로 처리하며 정상 설정의 활성화를 되돌리는 사유로 쓰지 않는다. 동일 인스턴스에서 읽기·파싱·교체를 직렬화하여 이전 검증 호출이 새 구성을 덮어쓰는 경쟁을 방지한다. 진행 중인 실행은 시작할 때 pin한 구성 사용. 단일 파일 내 중복 id/key, 미등록 type, unknown field, 잘못된 bound value/기간/범위, schemaVersion 불일치를 오류로 처리. 정상 설정 → 미등록 source, disabled raw SQL, platform mismatch 설정 → 정상 설정의 회복과 partial activation 방지를 테스트한다.
- 새 구성 오류 시 마지막 정상 구성이 존재한다면 그것으로 검증을 수행하되 report에 config 상태 STALE과 오류, 실제 사용 hash를 기록하고 전체 상태는 ERROR로 표시한다. 최초 구성부터 오류인 경우 SQL을 실행하기 전에 config ERROR를 반환한다. 롤백은 이전 YAML 복원으로 수행.
- ConfigMap 전파는 Pod마다 지연이 있을 수 있으므로 run마다 config hash/version 기록. 기본 동작은 다음 호출에서 이미 마운트된 새 파일을 사용. 버전을 명확하게 고정해야 하는 배포는 versioned ConfigMap 및 rollout을 사용할 수 있다. 실제 동시 활성화가 필요한 경우에는 호스트 오케스트레이션으로 별도의 활성화 경계를 마련한다.
- YAML parser 후보는 Jackson YAML(소비자의 BOM과 맞는 호환 버전), 명시적인 type registry, 제한된 파일/collection 크기, duplicate-key 및 unknown-field 거부, 임의 객체 타입 역직렬화 제한. DB/클라우드 자격증명은 호스트가 adapter를 등록할 때 제공하는 DataSource/BigQuery client 및 Secret 또는 해당 플랫폼 인증에서 제공한다. Spring Boot는 환경별 외부 파일 및 환경변수 설정을 지원한다. [Spring Boot 3.5 external config](https://docs.spring.io/spring-boot/3.5/reference/features/external-config.html), [Jackson YAML upstream](https://github.com/FasterXML/jackson-dataformats-text)

## 4. 초기 검증 카탈로그

기본 데이터 품질 검사와 이상 탐지 모두 MySQL/H2의 v0.1 범위다. v0.2와 v0.3에서 동일한 P0 계약을 기준으로 Trino/Iceberg와 BigQuery 지원 범위를 검증해 기록한다. 원본 패키지 전체 함수 수에 맞추기 위해 초기 범위를 확장할 필요는 없다.

| 우선도 | 분류 | rule type / 기능 |
|---|---|---|
| P0 | Schema | column_exists, required_columns |
| P0 | Volume | row_count_between, grouped_row_count_between |
| P0 | Completeness | not_null, null_ratio_between, required time buckets |
| P0 | Validity | values_between, values_in_set, column_pair_comparison |
| P0 | Integrity | unique, compound_unique |
| P0 | Freshness | freshness, 미래 시각 검출 옵션 |
| P0 | Aggregation | aggregate_between (COUNT, MIN, MAX, SUM, AVG), 그룹별 집계 |
| P0 | Time series anomaly | rolling_mean_deviation (signed/both), previous_period_change |
| P0 | Domain extensibility | unexpected_rows, custom RuleProvider 등록 |
| P1 | Reconciliation | 동일 DB 내 row count/aggregate 비교와 절대·상대 오차 |
| P1 | Coverage & distributions | expected group set, 날짜 간격 일반화, 변동성/표준편차, quantile 등 필요에 따른 추가 |
| P2 | Observability | 저장된 결과 기반 historical metrics, 자동 baseline 탐지, drift |

P0에서 time bucket 완전성은 일/시간 단위, 명시한 유한한 검사 구간, 설정한 zone의 경계를 지원한다. 날짜/시간 bucket 생성은 상한을 두고 빈 bucket 검출에 필요한 기대 집합을 생성한다. 의도적으로 데이터가 없는 날은 명시적 exclusion 가능 여부를 후속 확장한다. group_by는 존재하는 그룹에 적용되며 전부 누락된 필수 그룹은 기대 그룹 규칙에서 별도로 처리한다.

### 4.1 초기 규칙 스키마 및 공통 판정 계약

단계 0에서 아래 의미론을 golden fixture와 함께 확정하며 설정 이름을 schema v1로 문서화한다. 기간/범위/임계치/비교 타입을 명시하고, 적용할 검사 범위 및 분모의 단위를 report에 포함한다.

| rule type | 필수/선택 설정과 의미 | 위반 단위/경계 |
|---|---|---|
| `column_exists`, `required_columns` | column 또는 non-empty columns. target schema와 비교 | 누락 column별 1; relation 자체 조회 실패는 ERROR |
| `row_count_between` | min/max 중 하나 이상, 0 이상 정수, min ≤ max | inclusive bounds. 실제 row count 0도 평가; 범위 밖이면 1개 aggregate 위반 |
| `grouped_row_count_between` | min/max 조건, non-empty groupBy | 존재 그룹별 rowCount, inclusive, 그룹당 1 위반. 그룹 자체 없음은 NO_DATA; 완전히 누락된 기대 그룹은 별도 P1 규칙 |
| `not_null`, `null_ratio_between` | column; ratio min/max는 [0,1] 범위. not_null은 NULL 행 금지 | not_null 위반 행 수, null ratio는 NULL count/전체 target count; 빈 target NO_DATA |
| `values_between` | column, typed min/max 중 하나 이상, inclusive 기본, lower/upperInclusive로 선택 | 대상 행 단위. NULL은 nullPolicy 적용 |
| `values_in_set` | 컬럼과 같은 타입의 non-empty, non-null values | 집합에 없는 eligible row 위반. NULL은 nullPolicy 적용 |
| `column_pair_comparison` | left/right columns, op(eq, ne, gt, ge, lt, le), 동일/호환 타입 | 조건 불충족 행. 비교 대상 NULL은 정책 적용 |
| `unique`, `compound_unique` | column 또는 non-empty columns | duplicate group에 속한 행 수; 초과 행·그룹 수 별도. NULL FAIL 위반과 중복 위반 중복 집계 없음 |
| `aggregate_between` | aggregate(count/min/max/sum/avg), column(필요 시), min/max, 선택 groupBy | 스칼라/그룹당 1 위반, inclusive, count는 실제 0, 의미 없는 aggregate NULL은 NO_DATA |
| `freshness` | time column, 양의 ISO Duration maxAge, 선택 futureTolerance(기본 0) | referenceTime 이하의 MAX가 cutoff(referenceTime-maxAge) 이상이어야 함. 관측 없음 FAIL; 미래값 위반 수 별도 |
| `required_time_buckets` | timestampColumn, bucket(hour/day), scope의 from/to 및 zone. 초기 전체 series의 시간 coverage | 기대 bucket별 1 위반. [start,end)의 정렬된 경계. 빈 대상이면 전체 기대 bucket 누락 |
| `rolling_mean_deviation` | column, partitionBy(선택), orderBy, previousRows, minBaselineSamples, thresholdPercent, direction(both/above/below), zeroBaselinePolicy, optional absoluteTolerance | 관측 행 단위; 아래 상세 계약 |
| `previous_period_change` | aggregate, column(필요 시), groupBy(선택), scope, thresholdPercent, direction, zeroBaselinePolicy, optional absoluteTolerance | 현재/직전 기간 group union 평가. 누락/이력/분모 처리 아래 상세 계약 |
| `unexpected_rows` | platform, effectiveTarget, sql, typed bind, raw SQL opt-in | SELECT 결과 1행당 위반 1, 0행 PASS, arbitrary 대상/범위는 custom. error는 별도 |

값 범위/집합/비교·uniqueness의 기본 nullPolicy=IGNORE, 지정 FAIL의 NULL 행은 위반. noDataPolicy=SKIPPED가 일반 기본이며 freshness/volume/time coverage 등 정의상 빈 대상 자체가 평가 가능한 규칙은 위 계약을 우선한다. 모든 최소/최대 구간의 한쪽 경계·동일 경계, 불합격률 허용 정책은 명시적으로 설정한다. v0.1의 기본은 허용 실패 수 0, warning severity는 WARN으로 판정한다. 허용 실패 수 옵션은 `maxFailures`(0 이상 정수, 이하 통과), 비율 옵션은 `maxFailureRatio`([0,1], eligibleCount 분모, 0분모 NO_DATA, 이하 통과)이며 집계·누락 그룹 등 분모 의미가 없는 규칙의 비율 옵션은 거부한다. 두 허용치가 모두 지정되면 둘 다 충족해야 통과한다.

문자열/비교 타입은 5.2의 portable contract 및 명시적 native semantics 적용 여부를 공유한다. groupBy NULL은 지정한 그룹 정책의 동일 그룹으로 처리하며 두 기간 비교에는 NULL-safe key 비교를 사용한다. P0 time bucket은 명시적 ZoneId 및 정렬된 [from,to) 즉시점 경계를 사용한다. hour/day 경계를 JVM에서 유한한 expected set으로 생성하거나 동일한 engine 방언으로 컴파일하고 instant로 비교한다. DST gap은 존재하는 경계만, 반복되는 시간은 서로 다른 Instant bucket으로 간주하고 23/25시간 day fixture를 제공한다. 초기에는 zone 정보가 명시된 timestamp/Instant를 요구한다. bucket 범위 상한, 경계 불일치 및 미지원 temporal type은 구성/기능 ERROR. 그룹별 예상 coverage 및 exclusion calendar는 P1 확장 기준으로 문서화한다.

### 4.2 시계열 이상 규칙 상세

`rolling_mean_deviation`은 동일 series 그룹에서 평가 대상 관측값 직전 M개 관측 행의 평균과 현재 값을 비교한다. 순서 키는 시간 컬럼 및 선택적 tie-breaker를 허용하고 그룹 내 순서가 결정적이어야 한다. 현재 행은 baseline에 포함하지 않는다.

- MySQL/H2/Trino/BigQuery에서 지원 여부와 의미론을 검증할 SQL window function의 `SUM(value) OVER (PARTITION BY ... ORDER BY ... ROWS BETWEEN M PRECEDING AND 1 PRECEDING)` 및 동일 frame의 COUNT로 평균에 필요한 합계와 관측 수를 구한다. M은 검증된 양의 정수 정책 범위 안에서만 SQL frame에 렌더링한다.
- evaluation scope의 시작 이전 관측값도 baseline 계산에 포함한 후 바깥 SELECT에서 평가 구간을 적용한다. 이력이 충분한데 먼저 현재 기간만 자르는 오류를 방지한다. 쿼리 dataset은 baseline에 필요한 과거 범위를 포함해야 한다.
- 비교식은 100 × (current - baseline) / abs(baseline). `direction: both`이면 절대값, above이면 양의 편차, below이면 하락 폭을 비교한다. N% 이상을 위반으로 본다. N은 0보다 큰 Decimal 퍼센트 단위로 정의한다(20 = 20%). 100%보다 큰 변화도 표현한다.
- M은 이전 M개 정렬된 행의 개수다. NULL은 실제 평균 계산에서 제외하되 유효 관측값 수를 별도로 세며 기본 최소 M개를 충족해야 한다. minBaselineSamples는 1..M, direction은 both/above/below 중 하나다. 부족하면 SKIPPED/INSUFFICIENT_HISTORY로 기록하고 필요 시 fail-on-no-data 정책 적용.
- 0 baseline은 상대 편차가 정의되지 않으므로 기본 zeroBaselinePolicy=skip으로 SKIPPED/UNDEFINED_BASELINE을 보고한다. zeroBaselinePolicy=fail은 위반으로 평가하고, absolute 정책은 양의 absoluteTolerance를 필수로 하여 방향 조건과 함께 abs 편차가 tolerance 이상이면 위반으로 평가한다. 비율 및 0 baseline 정책은 rolling_mean_deviation과 previous_period_change 모두 공유한다. 현재 값 NULL은 NULL 정책 적용. 정확 수치 타입의 경계 판정은 baseline 합 S, 유효 개수 C를 사용하여 양방향 기준으로 100 × abs(current × C − S) ≥ N × abs(S)를 검사한다(방향별 부호 판정 추가). 평균을 먼저 반올림하지 않는다. DECIMAL 정밀도/범위 초과는 ERROR로 보고하고 관측 평균 표시용 반올림과 내부 판정을 구분한다. 근사 수치 타입은 정밀도/허용오차 계약을 별도로 테스트한다.
- 동일 partition 내 order key 조합이 중복되거나 NULL이면 이 규칙의 실행을 오류로 보고한다. 미래값, 구간 밖 데이터 혼입과 단위 차이는 명시적 계약 및 개별 규칙으로 검증한다. 여러 행 중 이력 부족과 실제 위반이 섞이면 eligibleCount/evaluatedCount/skippedCount와 사유별 건수 및 정확한 violation count를 제공한다. 허용 위반 수·비율을 초과하면 severity에 따른 FAIL/WARN, 허용치 이내이며 평가하지 못한 행이 있으면 기본 SKIPPED, 그 외에는 PASS로 집계한다. 허용된 위반의 정확한 수와 관측값도 report에 남긴다. 정상/허용된 이상/이력 부족이 섞인 golden fixture로 평가 범위 및 상태를 검증한다.
- `previous_period_change`는 동일 group의 현재 집계 구간과 직전 동일 길이 집계 구간의 값 변화를 비교한다. 구간은 [start, end)와 referenceTime/zone으로 결정한다. 첫 버전은 완료된 현재 구간과 바로 이전 동일 길이 구간(instant duration)을 SUM/AVG/COUNT 등으로 비교한다. 호출자는 windowEnd를 완료된 watermark 이하로 정하고 windowEnd ≤ referenceTime 조건을 검증한다. 현재/직전 구간의 그룹 합집합을 평가하므로 이전에 존재했던 그룹이 현재 완전히 누락되면 위반으로 보고한다. 새 그룹의 이력이 없으면 기본 SKIPPED(설정으로 FAIL 가능). 비교 기간 모두 비어 있으면 NO_DATA 정책을 적용한다. 각 기간의 집계 NULL/미평가 값은 NO_DATA로 처리하고, COUNT를 선택했을 때 0의 실제 관측과 그룹 존재 여부를 별도 metric으로 보존한다.
- 성능 목표는 그룹·정렬 인덱스와 검사 기간을 활용해 계산할 이력 범위를 제한하는 것이다. 필요 시 호출자가 최대 lookback 또는 시작점을 설정하며 M개를 확보할 수 없으면 이력 부족으로 보고한다. 초기 EXPLAIN 및 실제 실행 비용 측정 후 최적화한다.

[MySQL window functions](https://dev.mysql.com/doc/refman/8.0/en/window-functions-usage.html), [MySQL CTE](https://dev.mysql.com/doc/refman/8.0/en/with.html), [MySQL aggregate functions](https://dev.mysql.com/doc/refman/8.4/en/aggregate-functions.html)

초기 테스트 예시

| 직전 3개 값 | 현재 값 | thresholdPercent | 방향 | 기대 결과 |
|---|---:|---:|---|---|
| 100, 100, 100 | 120 | 20 | both | FAIL |
| 100, 100, 100 | 119.99 | 20 | both | PASS |
| 100, 100, 100 | 80 | 20 | below | FAIL |
| 100, 100, 100 | 80 | 20 | above | PASS |
| 100, 100 | 120 | 20 | both | SKIPPED (이력 부족) |
| 0, 0, 0 | 1 | 20 | both | SKIPPED (baseline 정의 불가, 정책에 따라 FAIL) |

### 4.3 도메인 규칙 추가 방식

1. 외부 YAML에서 제공되는 built-in 규칙 조합 및 파라미터 변경.
2. `unexpected_rows`의 단일 SELECT 입력. 0건이면 PASS, 위반 결과는 count를 완전히 계산한 후 제한된 샘플만 반환. 집계값 불일치, 데이터 관계의 모순, 도메인 불변조건을 SQL에 표현 가능. 비활성화/재설정도 YAML에서 제어.
3. Kotlin custom `RuleProvider`는 별도 모듈/호스트에서 타입 이름과 파라미터 검증, 실행 계획과 결과 평가를 등록. 파라미터는 YAML에서 로딩. 연산이 단순하지 않은 규칙도 DB 집계/실패 결과에 기반해 구현 가능. 등록 충돌 및 미등록 rule type은 설정 오류.

## 5. 실행 의미론과 운영 품질

### 규칙 계약

| 상황 | 제안한 규칙 |
|---|---|
| 일반 컬럼 값 검증의 NULL | 대상 자체가 0건이면 NO_DATA. NULL FAIL 정책에서는 NULL을 위반으로 평가하고 IGNORE 정책에서는 NULL 제외 후 eligibleCount=0이면 NO_DATA. not_null 및 null_ratio는 전체 행 집합이 대상 |
| 검사 대상 0건 또는 IGNORE 적용 후 대상 0건 | SKIPPED/NO_DATA 기본. row_count는 실제 0을 평가, freshness는 기준 시각 이하의 유효한 관측이 없으면 실패, 명시적으로 fail-on-no-data 적용 가능 |
| 규칙의 미지원 데이터 타입/실행 불가 | ERROR와 원인 코드. 스키마 존재 검사에서 존재하지 않는 필수 컬럼은 데이터 FAIL |
| 유일성 | 기본 실패 단위는 위반 그룹에 속한 전체 행 수이며 중복 그룹 수 및 초과 행 수도 별도 metric. NULL IGNORE의 복합 키는 구성 컬럼 하나라도 NULL이면 제외, NULL FAIL은 해당 행을 위반 처리하며 중복 위반과 중복 집계하지 않음 |
| ratio | eligibleCount 기준, 0 분모는 별도 상태. exact count는 Long으로 처리 |
| 집계 | COUNT=0과 AVG/SUM 등 NULL 값을 규칙별 구분. DECIMAL/정수는 BigDecimal/정수로 처리 |
| 시간 | Clock 기반 검증 기준 시각을 한 실행에서 고정. 시간 구간 [from, to). TIMESTAMP와 DATETIME의 zone/해석 명시 |
| time series | 그룹, 결정적 order, baseline 포함 범위, 최소 샘플, 방향/경계, 0 baseline 명시 |
| 실패 샘플 | 기본 0건, 요청 시 상한 및 허용 컬럼 지정. 샘플 수는 전체 실패 수에 영향을 주지 않음 |
| 보고서 | 검증 상태와 severity, 실패 단위, expected/observed, count, config hash, 실행 오류와 run id를 반환 |

MySQL의 NULL 연산은 3값 논리를 사용하며 count(*)와 count(column)의 의미가 다르다. TIMESTAMP는 세션 zone과 UTC 간 변환을 하지만 DATETIME의 의미는 다르다. 모든 수치 및 날짜 규칙에 대한 계약과 fixture를 작성한다. [NULL](https://dev.mysql.com/doc/refman/8.0/en/problems-with-null.html), [비교 연산](https://dev.mysql.com/doc/refman/8.0/en/comparison-operators.html), [시간 타입](https://dev.mysql.com/doc/refman/8.0/en/datetime.html)

### DB 실행 및 보안

- JDBC DataSource는 호출자 제공. 독립 connection을 제공하는 read pool/endpoint를 사용한다. MySQL adapter의 snapshot 모드에서는 다음 원칙을 적용한다. 진행 중인 호스트 트랜잭션의 connection을 반환할 수 있는 TransactionAwareDataSourceProxy는 독립 실행용으로 직접 전달하지 않는다. 단일 suite run은 독립적으로 관리하는 하나의 연결과 짧은 읽기 전용 트랜잭션에서 실행한다. InnoDB REPEATABLE READ의 동일 스냅샷을 사용해 정확한 실패 수와 샘플을 맞춘다. 테이블이 동시에 업데이트될 때도 일관된 범위로 계산한다. 동일 MySQL 인스턴스의 metadata로 검증한 직접 InnoDB 테이블과 adapter compiler가 생성한 결정적 non-locking SELECT를 snapshot 모드에서 지원한다. 다른 storage engine, view 및 raw/비결정적 SELECT의 snapshot 모드는 capability 오류로 처리한다. [MySQL READ ONLY transaction](https://dev.mysql.com/doc/refman/8.0/en/commit.html), [consistent reads](https://dev.mysql.com/doc/refman/8.4/en/innodb-consistent-read.html)
- 라이브러리 생성 SQL은 구조화된 column/table 식별자와 타입 있는 조건을 사용. dialect별 구성 요소 검증 및 escaping(MySQL/BigQuery backtick, H2/Trino double quote 등의 실제 방언), 값은 JDBC PreparedStatement 또는 BigQuery typed query parameter bind. 식별자 자체는 값 parameter로 전달할 수 없으므로 별도 identifier contract가 필수다. [MySQL PREPARE](https://dev.mysql.com/doc/refman/8.0/en/prepare.html)
- YAML raw SELECT 및 Kotlin native plan은 운영자가 제어하는 trusted source에서 소스별 명시적 opt-in으로 허용하며 기본값은 비활성이다. QueryRef, unexpected_rows, NativeQueryPlan 및 외부 RuleProvider의 native SQL은 동일한 실행 gate를 거친다. 플랫폼별 검증된 단일 read-only SELECT/SELECT CTE 구문 부분집합을 parser/validator로 확인하고 검증 불가·다중 statement·DDL/DML(CTE 포함)·locking/INTO·세션 변수 할당·승인되지 않은 side-effect routine/external function을 거부한다. 구현 단계에서 dialect별 parser/metadata 검증 스파이크를 먼저 수행하고 입증한 syntax만 허용한다. BigQuery job은 가능한 제출 전 dry run SELECT statement type도 확인한다. 실행 계정은 데이터 쓰기 및 FILE/루틴·external function 등 부수효과 권한을 제한하며 운영자가 등록한 SQL도 신뢰된 코드로 취급한다. SQL 텍스트에 사용자 입력이나 런타임 값을 그대로 삽입하지 않는다. 동일 실행의 관측/실패 수·샘플을 재조회하는 쿼리는 결정적이어야 하며 기준 시간은 NOW()/RAND() 등 변동 표현 대신 가능한 bound 값으로 전달한다. 단일 쿼리 계약, 해당 SELECT를 파생 테이블로 사용할 수 있는지 검증, 서버/플랫폼 쓰기 제한과 최소 읽기 권한을 설정하며 JDBC의 multi-query 비활성화, BigQuery에서는 job 실행 범위/쿼리 유형/과금 한도를 확인한다. 단순 SELECT 접두사 검사가 임의 SQL에 대한 보호 장치 역할을 한다고 가정하지 않는다.
- 기본 샘플 미수집, 상세 SQL/바인딩 값/원본 데이터/민감 오류의 일반 로그 노출 제한. 플랫폼 오류는 category, JDBC SQLState/code 또는 native job error code, query/job id 등 진단 가능한 안전한 정보로 반환.
- Statement timeout, suite deadline, connection acquisition/driver timeout을 설정 가능한 값으로 제공하거나 호스트 설정과 연계한다. 제안 초기 statement timeout 30초, suite deadline 120초(설정 읽기 이후 metadata 및 connection/job 확보, fetch를 포함), sample cap 20행(요청 시). RunBudget은 required(요구한 acquisition/network/statement/cancel 지원이 확인된 실행 경로) 또는 cooperative(실제 적용 가능한 한도 표기)로 정의한다. 기본 cooperative에서 deadline 도달 시 추가 쿼리 금지, 현재 작업 취소 요청, terminal 여부 확인 및 결과 기록을 수행하고 hard deadline으로 표기하지 않는다. required가 등록 source의 acquisition/read/driver 등 한도나 지원 가능한 종료 계약을 충족할 수 없으면 preflight ERROR. pool acquisition/metadata/fetch 및 각 statement의 제한은 남은 시간을 넘지 않도록 검증 가능한 설정을 등록한다. 요청 취소 후 실패/손상 connection의 rollback/close 및 pool dispose/eviction을 adapter 정책으로 제공하고, 확정 종료가 불가하면 CANCEL_UNCONFIRMED 상태를 기록하며 해당 resource를 정상 재사용하지 않는다. pool 고갈, slow fetch, network failure, 서버 취소 미확정까지 fixture로 검증한다. MySQL SELECT execution time hint는 적용 가능한 query에 선택적으로 사용. Timeout 후 정상 연결 반환, 손상 연결 폐기 및 후속 쿼리 동작을 실제 드라이버로 테스트한다. [JDBC Statement](https://docs.oracle.com/en/java/javase/17/docs/api/java.sql/java/sql/Statement.html), [MySQL MAX_EXECUTION_TIME](https://dev.mysql.com/doc/refman/8.0/en/optimizer-hints.html)
- 소규모 순차 실행으로 시작하고 실행 내 동일 source + platform + snapshot/consistency + dataset + scope + parameter + metric의 재사용, 호환 집계 쿼리 묶음을 도입한다. 정확한 집계와 샘플 진단은 pinned snapshot일 때만 별도 쿼리로 분리하며 statement mode에서는 동일 operation으로 결합한다. 필요한 행만 전송. 전체 row나 지표 무제한 캐시는 사용하지 않는다.
- 결과 후처리는 호스트에서 수행한다. 일반 validate는 WARN/FAIL/ERROR를 구조화된 결과로 반환하고 호스트의 알림 및 운영 정책을 연결할 수 있다. 관측 지표는 PASS인 경우도 반환해 변화 추적에 활용한다.
- replica 이용 시 lag로 인해 적재 직후 false positive가 가능하다. 완료된 partition/watermark 또는 적재 기준 시각을 사용하고 충분한 일관성을 보장하는 endpoint를 호스트에서 선택한다.

### 5.1 플랫폼별 실행·지원 계획

| 항목 | MySQL / H2 (v0.1) | Trino + Iceberg (v0.2) | BigQuery (v0.3) |
|---|---|---|---|
| 대상 | 테이블/뷰/파라미터 SELECT | 우선 Iceberg catalog의 테이블 및 읽기 SELECT, 검증된 view/connector 범위 | 우선 BigQuery managed table, logical view 및 읽기 SELECT(가능한 일관성 모드) |
| 실행 API | JDBC 전용 adapter, 독립 connection | Trino JDBC coordinator query | Java client QueryJobConfiguration / Job |
| Snapshot | MySQL InnoDB RR, H2 실제 snapshot isolation fixture | Iceberg 테이블별 snapshot + FOR VERSION AS OF. transaction 보장은 별개 capability | 지원 테이블 FOR SYSTEM_TIME AS OF 고정 시각. session transaction은 후속 검토 |
| Statement mode | 개별 SELECT, 보고서에 표시 | 개별 Trino query | 독립 query job |
| 타입 | H2/MySQL normalized scalar와 backend별 native precision | DECIMAL 최대 38, TIMESTAMP(6)와 WITH TIME ZONE, nested 별도 지원 | INT64, NUMERIC/BIGNUMERIC, TIMESTAMP/DATETIME, nested 별도 지원 |
| 시간 제한 | JDBC timeout, 서버/driver 정책, H2 지원 범위 | query_max_run_time 등 실제 session/server 한계 | job deadline, cancel request 후 terminal 확인 |
| 실행량 제어 | scope/index/timeout/제한된 전송 | partition filter, scan bytes 정책 및 query stats | partition filter, dry run, maximumBytesBilled, 처리/청구 bytes |
| 자격 | 호스트 read DataSource, 권한 제한 | 호스트 인증 및 catalog/data/metadata read 권한 | 호스트 Java client/ADC 등 제한된 dataset read 및 query jobs 권한 |

**MySQL/H2.** MySQL 테스트는 InnoDB, 세션 zone, collation, DECIMAL, timeout, snapshot을 실제 8.0 및 8.4에서 확인한다. H2는 native dialect 및 embedded named in-memory database를 사용한다. H2의 `Connection.setReadOnly()`는 쓰기 금지 보장을 제공하지 않고 네트워크 timeout 지원도 제한적이므로 권한으로 쓰기를 제한하고 지원되는 statement timeout을 사용한다. snapshot 모드는 H2의 실제 격리 수준 및 phantom/read consistency를 fixture로 확인하여 지원 여부를 선언한다. MySQL compatibility mode 결과는 별도 테스트 증거로만 기록한다. [H2 compatibility](https://www.h2database.com/html/features.html#compatibility), [H2 JdbcConnection](https://www.h2database.com/javadoc/org/h2/jdbc/JdbcConnection.html)

**Trino + Iceberg.** Trino connector의 table type을 식별해 Iceberg snapshot capability를 활성화한다. 버전 고정이 가능한 structured table scan에서는 Iceberg의 현재 참조(branch/head) 또는 history/refs metadata를 통해 실제 current snapshot을 확인하고 `FOR VERSION AS OF`를 적용한다. 단순히 `$snapshots`에서 최신 생성 시각을 골라 rollback된 head를 오판하지 않는다. 실제 current ref 조회 방법은 pinned Trino/Iceberg 스파이크에서 결정하며 default branch 기준으로 검증하고 다른 branch/tag는 별도 capability로 둔다. rollback(이전 snapshot 재활성), branch 선택/오류, 만료 및 schema evolution fixture를 포함한다. 동일 run에서 같은 snapshot id를 사용, 오류·만료 등을 결과에 표시하며 여러 catalog의 원자적 snapshot을 일반화하지 않는다. Trino JDBC와 coordinator 버전을 함께 고정하며 `system.jdbc` metadata 권한 및 connector 권한을 별도로 검사한다. JDBC prepared statement와 typed values, explicit session time zone, statement cancel/server query terminal 상태, 실제 query ID/scan statistics를 검증한다. scan bytes limit은 서버/connector에서 지원되는 정책을 capability로 표시한다. hard scan budget을 지정한 경우 이를 보장할 수 없는 source는 preflight에서 ERROR로 처리한다. [Trino JDBC](https://trino.io/docs/current/client/jdbc.html), [Iceberg snapshot/타입](https://trino.io/docs/current/connector/iceberg.html#using-snapshots), [Trino query management](https://trino.io/docs/current/admin/properties-query-management.html), [client protocol](https://trino.io/docs/current/develop/client-protocol.html), [Trino DECIMAL](https://trino.io/docs/current/language/types.html#decimal)

Trino 테스트는 TrinoContainer, Iceberg REST catalog, S3 호환 로컬 object storage로 구성하는 독립 통합 fixture를 기본 후보로 한다. pinned image 및 catalog 설정을 초기 스파이크에서 검증하고 실제 Iceberg 테이블 생성·갱신·snapshot query를 시험한다. Trino에 대한 지원 표기는 실제 Trino/Iceberg fixture 통과 후에 적용한다. [Testcontainers Trino](https://java.testcontainers.org/modules/databases/trino/), [Iceberg local quickstart](https://iceberg.apache.org/spark-quickstart/), [Trino REST catalog](https://trino.io/docs/current/object-storage/metastores.html#rest-catalog), [Trino S3](https://trino.io/docs/current/object-storage/file-system-s3.html)

**BigQuery.** JDBC 의존성을 추가하지 않고 공식 BigQuery Java client를 사용한다. 데이터 source별 project/billing project/location, GoogleSQL mode, query parameter 타입, deadline/cost policy를 갖는다. Named 또는 positional 방식 중 하나로 파라미터를 전달한다. Java client의 `NUMERIC/BIGNUMERIC`과 `Instant/LocalDateTime` 매핑으로 native precision을 보존한다. 첫 지원 범위는 top-level scalar column과 scalar 집계다. array/struct/JSON 및 nested path는 개별 capability 테스트 후 확장한다.

- 구조화된 table에 실제로 지원되는 경우 `FOR SYSTEM_TIME AS OF`(지정된 asOf Instant 및 retention 제한)를 적용한다. 해당 시각의 data/schema 조회 계약을 검증한다. independent job 간 동일 snapshot은 보장되지 않으므로 view/opaque SELECT 등 지원하지 않는 target은 statement 모드 선택 필요. [BigQuery time travel](https://docs.cloud.google.com/bigquery/docs/time-travel), [쿼리 구문](https://docs.cloud.google.com/bigquery/docs/reference/standard-sql/query-syntax#for_system_time_as_of), [transactions](https://docs.cloud.google.com/bigquery/docs/transactions)
- Job submission/reload/wait/cancel 및 terminal state를 어댑터에서 다룬다. job 제출 전에 runId+operationId+stable attempt identity를 바탕으로 결정적인 caller-generated job id 및 location/project를 정하고 기록한다. 제출 결과가 불확실하거나 polling timeout이면 같은 id/location을 조회해 상태를 복구하고 결과를 알 수 없는 상태에서 새 id로 재제출하지 않는다. 클라우드 cancel은 요청 결과와 확정 종료 상태를 구분하고 미확정이면 report에 기록한다. Job id, billing project/location, cache hit, scanned/processed/billed bytes, slot ms(가능 시)를 report의 실행 메타데이터로 제공한다. [Job](https://docs.cloud.google.com/java/docs/reference/google-cloud-bigquery/latest/com.google.cloud.bigquery.Job), [QueryStatistics](https://docs.cloud.google.com/java/docs/reference/google-cloud-bigquery/latest/com.google.cloud.bigquery.JobStatistics.QueryStatistics), [jobs.query](https://docs.cloud.google.com/bigquery/docs/reference/rest/v2/jobs/query)
- 대상 스캔은 scope/partition 조건과 metric 통합을 사용하며, dry run 예상 bytes 및 `maximumBytesBilled`를 on-demand 쿼리당 상한으로 적용한다. suite bytes budget 적용 시 제출 전 job cap을 남은 예산에서 예약하고 확정된 billed bytes로 정산한다. submission/terminal/billing 결과가 불확실한 job의 예약 상한을 해제하지 않으며 추가 job은 실행하지 않는다. 0 예산, 통계 부재, cap 초과 및 중복 제출 방지 fixture를 테스트한다. on-demand bytes cap 적용 조건이 충족되지 않거나 통계가 불명확해 required cost 정책을 준수할 수 없다면 실행 전/해당 시점 ERROR. 일반 결과에 비용 제한의 실제 적용 여부를 표시한다. LIMIT은 스캔 비용 상한 역할을 하지 않는다. [Run queries/dry run](https://docs.cloud.google.com/bigquery/docs/running-queries), [Cost best practices](https://docs.cloud.google.com/bigquery/docs/best-practices-costs)
- 스키마는 table metadata API와 정보 schema의 해당 범위/version을 사용하고, 갱신 직후 INFORMATION_SCHEMA 반영 지연을 고려한다. Native type, 쿼리 location 및 partition 정보 일치 여부를 확인한다. [INFORMATION_SCHEMA.COLUMNS](https://docs.cloud.google.com/bigquery/docs/information-schema-columns), [Manage table schemas](https://docs.cloud.google.com/bigquery/docs/managing-table-schemas)
- 테스트는 fake job client 기반 제출/응답/취소/오류 리트라이 단위 테스트와 실제 BigQuery opt-in conformance(독립 test project/dataset, 지역, 최소 권한, per-job 비용 상한)로 나눈다. Emulator나 sandbox 결과로 운영 지원을 확정하지 않는다. 별도의 승인된 테스트 환경에서 actual job이 통과해야 해당 capability의 지원을 선언한다. [BigQuery sandbox](https://docs.cloud.google.com/bigquery/docs/sandbox), [Parameterized queries](https://docs.cloud.google.com/bigquery/docs/parameterized-queries), [GoogleSQL data types](https://docs.cloud.google.com/bigquery/docs/reference/standard-sql/data-types)

### 5.2 공통 규칙의 플랫폼 간 의미론

공통 rule type과 YAML 파라미터, status 및 실패 단위를 모든 지원 플랫폼에서 유지한다. 비교의 기본 `semantics: portable`은 명시적 타입과 비교 규칙을 요구한다. scalar text에는 NFC/NFD 등의 자동 변환 없이 UTF-8/codepoint exact 비교(대소문자/악센트/후행 공백 구분)를 adapter가 입증할 수 있을 때 사용한다. 정확 비교를 지원하지 않는 native column/collation 조합은 capability error. 선택한 `semantics: native`는 실제 DB collation/비교 타입/precision이 의미론을 정하며 report에 명시한다. native collation(예: 문자열 대소문자), 시간대, timestamp precision, 숫자 precision/overflow, implicit cast의 차이를 adapter 문서 및 테스트로 드러낸다. 지원 가능한 비교에는 명시적 타입, canonical boundary, case policy(backend default 또는 지원하는 명시적 비교)를 적용한다. portable exact 숫자 기본 목표는 DECIMAL(38,9) 표현 가능 범위(정수부 ≤29자리, 소수부 ≤9자리)이며 연산 중간값까지 표현 범위를 검증한다. 엔진/함수별 정밀도 한계를 실제 conformance에서 확인하고 정확성을 보장하지 못한 지원 조합은 ERROR로 처리한다. portable timestamp 파라미터 기본 정밀도는 microsecond 이하, Instant와 LocalDateTime 구분, 변환 zone 및 모호한 DST 입력 정책을 명시한다. 초과 native type/정밀도는 명시적인 지원 범위 또는 ERROR로 처리한다. 모든 비교를 Double 또는 문자열로 변환하지 않는다. SQL custom query는 플랫폼별이며 표준 규칙의 portable parity 판정에서 분리해 각 dialect의 실제 동작을 테스트한다. shared fixture에 대소문자·악센트·후행 공백 문자열, reserved/quoted identifier, exact decimal 반복 소수/경계/overflow, NULL 및 DST gap/overlap과 TZ precision을 넣는다. native semantics의 예상 차이는 별도로 테스트한다.

### Spring 통합

Spring Boot starter 형태의 선택 모듈에서 `@AutoConfiguration` 및 조건부 bean으로 Validator, DataSourceRegistry와 RuleRegistry를 제공한다. 호스트는 사용할 플랫폼 artifact와 adapter bean을 명시적으로 등록하거나 검증된 adapter별 조건부 확장 설정을 사용한다. 단일 JDBC DataSource 자동 연결은 명시된 경우에만, 여러 DataSource/BigQuery client는 논리 source id 및 caller bean/qualifier로 선택한다. 표준 bean과 설정값은 override 가능하게 한다. [Custom auto-configuration](https://docs.spring.io/spring-boot/reference/features/developing-auto-configuration.html)

```mermaid
sequenceDiagram
    participant App as Host pipeline
    participant Db as Data platform
    participant Validator
    participant Handler as Host result handler
    App->>Db: Write + commit
    App->>Validator: validate(suite, scope)
    Validator->>Db: Read-only validation context + metrics
    Db-->>Validator: Observed values / failures
    Validator-->>App: Validation report
    App->>Handler: Notify / gate / persist
```

적재 완료 후 커밋된 데이터를 검사하는 것을 기본 통합 패턴으로 사용한다. Spring에서는 transaction을 수행한 서비스 메서드가 반환된 뒤의 배치 완료 경계를 기본 호출 위치로 둔다. AFTER_COMMIT listener에서 호출한다면 기존 connection이 반환되기 전일 수 있으므로 독립 DataSource/새 실행 경계를 확보하고 pool 고갈을 피해야 한다. 작은 connection pool에서 두 경로를 테스트한다. 커밋 후 발견한 FAIL의 후처리는 호스트 정책으로 처리하며, 데이터 공개 이전에 차단이 필요하면 staging/promote 전략을 서비스에서 설계한다. JDBC 계열 Spring raw DataSource 연결은 외부 트랜잭션에 자동 참가하지 않으므로 현재 거래에 참여하는 옵션은 후속 별도 계약으로 검토한다. [Spring transaction events](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/event/TransactionalEventListener.html), [Spring JDBC connections](https://docs.spring.io/spring-framework/reference/data-access/jdbc/connections.html)

주기 실행은 호스트 scheduler 또는 EKS CronJob이 같은 validate API를 호출한다. 다중 Pod 환경은 scheduler 중복 방지와 결과 알림 deduplication을 호스트에서 관리한다. runId, suiteId, window와 config hash를 후처리에 제공해 재실행 추적에 활용한다.

## 6. 실행형 샘플 애플리케이션과 더미 데이터

실제 라이브러리 공개 API를 사용하여 새 checkout 환경에서 운영 데이터 및 클라우드 인증 없이 실행할 수 있어야 한다. Spring Boot 콘솔 샘플 앱을 기본 제공하고, 자동화된 conformance 및 MySQL Testcontainers 테스트를 함께 둔다. 샘플이 라이브러리와 독립된 모듈이라 실제 소비 프로젝트의 사용 경험도 검증한다.

### 6.1 예정 디렉터리

```text
kotlin-data-expectations/
  expectations-core/
  expectations-sql/
  expectations-jdbc/
  expectations-mysql/
  expectations-h2/
  expectations-yaml/
  expectations-spring-boot/
  testkit/
  examples/
    fixtures/
      observations.csv                # 공통 고정 논리 데이터
      scenarios/                      # 시나리오 입력 및 기대 metric/status
    demo-app/
      build.gradle.kts
      src/main/kotlin/.../DemoApplication.kt
      src/main/kotlin/.../DemoRunner.kt
      src/main/kotlin/.../DemoDataSeeder.kt
      src/main/resources/
        application.yaml
        expectations-h2.yaml
        expectations-mysql.yaml
        db/h2/                        # H2 fixture DDL
        db/mysql/                     # MySQL fixture DDL
      src/test/kotlin/.../DemoSmokeTest.kt
      compose.yaml                     # 로컬 MySQL 전용 disposable DB
      eks/configmap-demo.yaml           # 디렉터리 마운트 및 파일 경로 env 예제
      eks/deployment-demo.yaml          # 샘플 설정 연결
      README.md
  README.md
```

- 샘플과 testkit이 같은 논리 fixture를 소비하도록 Gradle resource 배치를 설정한다. DDL/insert 타입은 각 엔진별로 관리하고 expected report를 독립 고정 fixture로 둔다. 의도된 실패 데이터는 오염된 경우를 직접 검증할 수 있도록 한다.
- 샘플의 기본 datasource는 named H2 in-memory database, timezone/Clock은 고정값. seeder는 독립 seed 권한으로 schema와 데이터를 만들고 validation에는 별도 읽기 계정을 사용한다. in-memory DB의 마지막 connection이 닫히기 전까지 bootstrap connection 또는 명시적 DB lifetime을 관리하며 실행 종료 시 정리한다.
- MySQL demo profile은 compose가 제공하는 전용 로컬 DB에만 쓰기·fixture 초기화를 허용한다. demo seeding은 별도 bootstrap 계정과 생성된 demo 전용 DB 이름/marker, 지정된 loopback endpoint를 확인한다. 외부 URL override 또는 marker 누락으로 동일 실행이 일반 DB에 연결되면 seed를 시작하지 않고 명확한 오류를 반환한다. 등록된 외부 datasource를 사용하더라도 라이브러리 실행 경로는 read-only이며 샘플은 임의 remote DB seeding을 실행하지 않는다. MySQL 8.0/8.4 근거는 별도의 Testcontainers conformance에서 확보한다.
- 기본 모듈의 core/adapter JAR에는 더미 데이터·샘플 앱·테스트 fixture가 포함되지 않도록 artifact 검증을 수행한다. 샘플 모듈은 라이브러리 Maven 배포 대상과 분리한다.

### 6.2 시나리오 및 관측값

| 시나리오 | 고정 데이터/설정 | 기대 결과 |
|---|---|---|
| valid | 여러 series의 충분한 이력(최근 3개가 100), 현재 값 110, 유효한 time buckets와 키 | 모든 필수 규칙 PASS; average deviation 10% |
| invalid | 현재 120 및 80 spike/drop(20% 이상 경계), duplicate key, NULL, 유효 범위 위반, stale/missing bucket, custom SQL 위반의 분리 fixture | 정의한 rule id별 FAIL/WARN, 정확한 실패 건수 및 관측값 |
| insufficient-history | 이력 2개, empty target, zero baseline | SKIPPED/INSUFFICIENT_HISTORY, NO_DATA 및 UNDEFINED_BASELINE. freshness/row_count의 no-data 위반 검증 |
| reload | 동일 프로세스 내 temp config의 threshold 20→25 교체, 동일 데이터(현재 120) 사용 | warning→PASS, config hash 변경 |
| invalid-config | 정상 파일을 malformed YAML로 교체 후 복원 | STALE/ERROR 및 마지막 정상 hash, 정상 파일 복구 뒤 새 결과 |

각 시나리오에서 읽기 대상과 유효 구간을 고정하고 rolling, uniqueness 등 독립 규칙 경계 검증을 위한 fixture를 분리한다. 테스트는 rule id, expected/observed, target/evaluated/skipped/violation count, status/reason/config hash를 검증하고 runId/duration은 구조 검증으로 다룬다.

### 6.3 사용자 실행 명령(구현 예정)

```bash
# Java 17+, 저장소 Gradle Wrapper. 기본 실행은 embedded H2
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=valid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=insufficient-history'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=reload'
./gradlew :examples:demo-app:bootRun --args='--demo.scenario=invalid-config'

# 실행 가능한 packaged 앱; archive 이름을 빌드에서 고정
./gradlew :examples:demo-app:bootJar
java -jar examples/demo-app/build/libs/expectations-demo.jar --demo.scenario=invalid --demo.report-path=./demo-report.json
java -jar examples/demo-app/build/libs/expectations-demo.jar --demo.scenario=invalid --demo.strict=true

# 로컬 MySQL demo (Docker 사용)
docker compose -f examples/demo-app/compose.yaml up -d --wait
./gradlew :examples:demo-app:bootRun --args='--spring.profiles.active=mysql --demo.scenario=invalid'
docker compose -f examples/demo-app/compose.yaml down

# 자동 검증 경로
./gradlew :expectations-core:test :expectations-h2:test :examples:demo-app:test
./gradlew :expectations-mysql:integrationTest
```

명령은 계획된 경로이며 구현 단계에서 실제 CLI/Gradle 옵션을 맞추고 README에 검증된 명령을 기록한다. 출력은 rule 상태·관측값 콘솔 요약 및 machine-readable JSON(`--demo.report-path`)을 제공한다. `--demo.config-path`는 실제 외부 파일을 선택하며 샘플 resource YAML은 기본 temp 파일을 생성하는 template로만 사용한다. 알려진 부적합·stale 오류 시나리오도 독립 expected report와 일치하면 exit 0, 불일치 또는 예상 밖 실행 오류는 non-zero. `--demo.strict=true`이면 명시적 policy에 의해 FAIL/ERROR 등이 발생했을 때 exit 2, 정상 결과는 exit 0, 예상 밖 실행 오류는 exit 1. packaged JAR에서 외부 file, JSON 내용과 exit code(정상/의도된 위반/오류), 두 실행 entrypoint를 실제 검증한다.

샘플 기본 실행은 외부 DB, Docker, 클라우드 인증이 없어도 동작(H2). 별도 MySQL profile 및 통합 테스트는 Docker runtime 전제. 해당 테스트를 요청했는데 runtime이 없으면 명확한 실패/미검증 상태로 표현한다. packaged JAR를 별도 프로세스에서 실행하는 smoke test를 추가하고 expected report와 종료 코드를 자동 검증한다. Spring Boot executable archives와 Gradle test fixture 기능은 공식 기능을 사용한다. [Boot packaging](https://docs.spring.io/spring-boot/3.5/gradle-plugin/packaging.html), [Gradle test fixtures](https://docs.gradle.org/current/userguide/java_testing.html#sec:java_test_fixtures), [Testcontainers runtime requirements](https://java.testcontainers.org/supported_docker_environment/)

## 7. 구현 단계와 독립 검증 기준

### 단계 0 — 설계 계약 및 프로젝트 기반 (v0.1)

- `settings.gradle.kts`, Gradle Wrapper, `build.gradle.kts`, module build files, version catalog 및 CI를 구성. JVM 타깃 17, 일관된 Gradle/Kotlin 버전, 공개 API visibility 및 별도 Spring 모듈.
- core/sql/jdbc와 adapter 모듈 경계, source registry, consistency mode, typed values, capability contract 설계. 공통 testkit 및 샘플 계획에 필요한 fixture/expected results 정의. 순수 JVM과 Spring Boot 소비 프로젝트용 독립 빌드 준비.
- 규칙 의미론, YAML schema, 오류 코드, config refresh 동작에 대한 계약 테스트 목록을 작성.
- 완료 조건은 Java 17에서 독립 라이브러리 빌드 및 SPI/RuleSpec 골든 계약과 multi-operation async fake spike 테스트가 가능하고 core dependency에 Spring/JDBC driver/YAML parser/native SDK가 없는 상태. 비-JDBC fake adapter contract로 core 실행이 Connection/DataSource에 고정되지 않았는지 확인.

### 단계 1 — MySQL/H2 이중 수직 구현 (v0.1)

- core의 DatasetRef, ExpectationSpec, ExpectationSuite, ValidationRequest/Report, RuleProvider, null/no-data 정책 구현.
- expectations-sql의 portable plan compiler와 jdbc 공통 지원, MySQL adapter, H2 adapter 구현. 각 실행 스코프, bind/metadata, timeout/자원 관리 및 capability 검사 구현.
- row_count_between, not_null, values_between를 통해 MySQL/H2의 테이블/뷰/파라미터 쿼리에서 입력 → metric query → report 흐름 검증. 동일 rule spec을 등록 source만 바꾸고 실행하는 conformance 테스트 작성.
- 완료 조건은 정상/실패/빈 범위/SQL 오류가 구별되고 SQL parameter와 자원 관리, count/sample 일관성 모드 및 capability 보고의 실제 MySQL/H2 동작을 확인하는 것. H2 sample proof용 작은 초기 scenario 실행.

### 단계 2 — 외부 YAML 및 도메인 확장 (v0.1)

- YAML schema v1, 규칙 registry, 구성 생성과 validation error 위치/경로, query bind, file snapshot/refresh 구현.
- 사용자 정의 unexpected_rows(platform scope 포함)와 Kotlin 외부 RuleProvider 등록 통합. dataSource id, logical relation 및 platform-specific QueryRef 검증.
- 완료 조건은 동일 실행 artifact로 YAML 변경 전/후 다른 결과를 얻고, 잘못된 파일/unknown type/duplicate id/invalid range는 오류 상태를 제공하며, 외부 규칙이 YAML 파라미터로 동작하는 것.

### 단계 3 — 초기 P0 카탈로그 및 시계열 (v0.1)

- row count/group rules, NULL ratio, unique/compound, schema, validity/pair, aggregate, freshness, time bucket 규칙을 P0 카탈로그만큼 구현.
- rolling_mean_deviation 및 previous_period_change, 부족 이력·0 baseline·다중 series·결정적 순서·날짜 경계 계약을 구현.
- 고정 공통 fixture와 engine-specific DDL로 H2/MySQL의 실제 수치/실패 수와 결과를 비교하고 engine-native 의미론은 별도 테스트한다. 기간 scope 적용 전 baseline 확보 및 동일 partition 내 이력 계산 테스트.
- 완료 조건은 P0 규칙마다 pass/fail 및 경계 사례, 재사용 가능한 YAML 예제가 존재하고 두 시계열 규칙에서 실제 이상 fixture를 발견하는 것.

### 단계 4 — Spring/EKS 및 실행형 샘플 앱 (v0.1)

- Spring starter의 조건부 bean, 설정 property, 외부 DataSource 및 RuleProvider, report hook 예제.
- 적재 직후 실행과 주기 호출 예제. ConfigMap directory mount와 파일 경로 env 설정 예제. 6장의 demo-app main/src/resources 및 더미 데이터 fixture·H2/MySQL profiles·실행 명령·JSON report·packaged smoke 구현.
- 동일 이미지/artifact에서 mount 파일 교체 후 검증 규칙과 결과 변화, 잘못된 파일의 정상 설정 유지 및 ERROR 기록, 실행 중 설정 고정 검증.
- 완료 조건은 Spring 앱이 두 호출 경로를 통해 동일 suite/report API를 사용하고 Pod 이미지 재빌드 없이 룰 변경 가능한 경로를 재현하는 것. 새 checkout에서 JDK/Gradle dependency만으로 H2 valid/invalid/insufficient-history/reload/invalid-config 시나리오를 실행하고 기대 report/exit code 및 bootJar 실행을 검증한다.

### 단계 5 — 성능·호환성·회귀·v0.1 릴리스

- MySQL 8.0과 8.4 pinned image 기반 Testcontainers 통합 테스트 및 H2 native 버전 매트릭스. Java 17(필수) 및 추가 Java 21 테스트, 별도 Spring Boot 3.x 소비자 빌드. H2 test/샘플은 Docker 없는 환경에서 통과하고 MySQL integration task는 실제 container로 검증한다.
- 기본 row/column metrics를 동일 scope에서 통합 쿼리로 계산하는 최적화는 실제 query count 판정으로 검증. 유일성/시계열은 EXPLAIN 및 생성된 fixture의 최대/평균 실행 지연, 결과 크기, 연결 점유 시간을 기록.
- 스파이크로 인위적 대용량(예: 100만 관측 row, 다중 group, 시간 인덱스) fixture와 실제 운영의 예상 workload를 측정한다. 대표 규모에서 허용 시간과 read DB 부하 예산은 실제 소비 프로젝트 정보로 확정하되, 모든 테스트에서 지원되는 timeout의 실제 적용/취소 상태와 샘플 상한을 검증한다. cooperative 실행은 hard deadline 보장으로 표기하지 않는다.
- 장애 주입 테스트: 권한 오류, SQL 오류, 네트워크/쿼리 시간 초과, 잘못된 구성, concurrent update 및 동시 호출. 정리 경로에서 connection/statement 누수 없음.
- Maven publishLocal 및 독립 build에서 jar 의존성 소비, Gradle composite build에서 Git submodule 경로를 가정한 소비 테스트. API 변경은 semantic versioning 및 source/binary compatibility 확인. [Kotlin compatibility](https://kotlinlang.org/docs/api-guidelines-backward-compatibility.html), [Gradle composite builds](https://docs.gradle.org/current/userguide/composite_builds.html), [Testcontainers MySQL](https://java.testcontainers.org/modules/databases/mysql/)
- 완료 조건은 unit/integration tests, lint/static analysis, compile/build, packaging, 실제 소비자 smoke 및 성능 리포트가 통과/기록된 상태.

### 단계 6 — Trino/Iceberg 어댑터 (v0.2)

- 계획된 `expectations-trino` 모듈 및 adapter registry 등록. Trino dialect, typed bindings/metadata, scalar/window/date compiler, query ID/cancel/deadline, connector별 capability 구현.
- 실제 Trino + Iceberg REST catalog + object store fixture의 pinned 구성 수립, Iceberg table 생성 및 snapshot 변경, time travel 검사 검증. native precision, timezone, collation, catalog/schema, schema snapshot, 권한 오류 및 scan budget/성능 테스트.
- P0 conformance suite를 실행하고 지원되지 않는 규칙/target/consistency 조합은 명시적 error 및 support matrix 처리. 목표 범위는 structured Iceberg relation의 P0 규칙과 statement-mode SELECT/검증된 view, snapshot pinning. core/RuleProvider/config/report 계약은 기존 소비 프로젝트의 호환성을 유지.
- 완료 조건은 실제 Iceberg 테이블에서 공통 row/freshness/rolling/custom 규칙이 동일한 의미론으로 동작하고, snapshot 동시 갱신, schema/expired snapshot, 서버 query cancel/종료, scan metrics 및 독립 소비자 smoke가 검증된 상태. MySQL와 H2 회귀 테스트 재실행.

### 단계 7 — BigQuery 어댑터 (v0.3)

- `expectations-bigquery` 모듈을 별도 native client 의존성으로 개발. GoogleSQL dialect 및 relation/project/dataset/location, typed params/result, query job lifecycle, dry run/bytes budget, job stats 및 오류 mapping.
- fake client에서 boundaries, timeout 이후 job 상태 추적 및 cancel, budget enforce, unsupported capability/schema/location 에러 검증. 별도 허용된 test project/dataset의 실제 integration job으로 P0 portable fixture 및 custom SELECT dialect, snapshot 가능한 structured table, statement-mode view/query, precision/시간, cost evidence를 확인.
- 완료 조건은 실제 BigQuery 테스트에서 지원하겠다고 선언한 규칙과 target/consistency가 통과하고, 비용 한도 초과 처리, 미확정 job 예약 유지/중복 job 억제/취소 상태, 결과 cap, native types/report를 검증한 상태. 테스트용 클라우드 환경 미확보 시 local tests만 통과한 상태로 표시하고 실제 지원 릴리스는 gate에 둔다. 이전 플랫폼 conformance/consumer smoke 재실행.

### 7.1 CI 및 호환성 지원 선언

| CI job(예정) | 릴리스 gate | 명령 및 실행 환경 |
|---|---|---|
| unit-contract | 모든 릴리스 | `./gradlew :expectations-core:test :expectations-sql:test :expectations-yaml:test :expectations-h2:test`, no-JDBC fake 및 외부 adapter/provider 소비 fixture, Java 17/21 |
| mysql-conformance | v0.1 이후 필수 | `./gradlew :expectations-mysql:integrationTest`, pinned MySQL 8.0/8.4 matrix |
| demo-package | v0.1 이후 필수 | `./gradlew :examples:demo-app:test :examples:demo-app:bootJar :examples:demo-app:packagedSmokeTest`, 외부 YAML·실제 exit code/JSON 및 두 실행 경로; MySQL demo 별도 smoke |
| package-compat | 모든 릴리스 | `./gradlew check publishToMavenLocal`, 독립 소비 및 composite build, artifact/dependency 목록, Kotlin 공개 API snapshot/ABI check 및 lint/static analysis |
| trino-iceberg-conformance | v0.2 이후 지원 릴리스 필수 | `./gradlew :expectations-trino:integrationTest`, pinned Trino/REST/S3 실제 container fixture |
| bigquery-conformance | v0.3 이후 지원 릴리스 필수 | `./gradlew :expectations-bigquery:test :expectations-bigquery:integrationTest`, 승인된 별도 cloud project/dataset/location 및 cap |

구현 시 실제 task path, Kotlin/Gradle/Spring/엔진·driver/image/SDK 버전을 pin한 지원 matrix를 작성한다. ABI check는 고정한 Kotlin Gradle plugin의 binary compatibility validation 또는 호환 검증 도구로 실행한다. 필수 real-engine CI job이 차단되거나 실패한 릴리스의 해당 플랫폼은 검증 대기/실패로 기록하며 성공 지원 선언을 보류한다. conformance 상태는 supported / unsupported(설계 계약상 제한 및 근거) / unverified(실행 증거 없음)를 구별한다. 성능 리포트는 데이터 규모, 실제 plan/statistics, 설정한 측정 범위를 기록하며 운영 SLA는 실제 소비자의 workload와 합의된 budget에 따라 별도 확정한다.

### 검증 체크리스트

| ID | 수용 기준 |
|---|---|
| A1 | MySQL/H2 테이블, 뷰, bound SELECT 결과에 대해 동일 suite 규칙 실행. 존재하지 않는 열, 알 수 없는 이름과 잘못된 SQL의 상태 구분 |
| A2 | P0 각 규칙에서 정상·위반·경계 입력 테스트. NULL, empty, duplicate, numeric precision, timezone 및 그룹 의미론 문서화와 테스트 |
| A3 | 시계열 spike/drop/평균 포함 제외 여부, history 부족, zero baseline, group 간 격리, scope 이전 baseline, duplicate ordering, 누락 그룹, 완료 기간 비교, 반복소수/음수/DECIMAL 경계 fixture가 정확한 결과를 반환 |
| A4 | YAML에서 신규 rule instance, 임계치, custom SELECT 추가 후 재빌드 없이 결과 변화. 외부 Kotlin RuleProvider도 YAML로 실행 |
| A5 | malformed YAML/unknown type/invalid params/중복 id는 오류. 정상 구성에서 잘못된 구성으로의 변경은 STALE+ERROR와 사용한 config hash를 보고. 동시 갱신과 진행 중 실행의 snapshot pin을 검증 |
| A6 | WARN/FAIL/ERROR/SKIPPED 구분 및 명시적 requireSuccessful 정책. 모든 report에 runId, suiteId, config hash, 관측/기대값 및 상태 근거 포함 |
| A7 | 읽기 전용 권한으로 실행하고 값에 특수문자/SQL 문자열을 넣어도 bound input 유지. 쓰기 동작이나 무한한 raw sample을 허용하지 않음 |
| A8 | MySQL에서 실제 쿼리/연결 timeout/error 후 정리 검증. 검증된 직접 InnoDB 테이블에서 compiler-generated deterministic SELECT의 동시 데이터 갱신에도 count/sample 일치(동일 InnoDB snapshot). 실행 deadline/sampling cap 적용 |
| A9 | Spring 없이 core/MySQL 또는 H2/YAML 사용 가능. Spring Boot 소비 앱의 적재 직후/주기 호출 예제 및 host handler 연결 |
| A10 | 독립 빌드 두 방식(Maven artifact / included build) 소비 검증. 실제 MySQL 8.0/8.4와 호환성 매트릭스, 빌드 및 테스트 결과 제공 |
| A11 | 쿼리 수, 반환 행 수, duration, 대표 fixture의 EXPLAIN으로 DB 부담 측정. 실제 팀과 합의한 workload 기준을 통합 전 검증 |
| A12 | v0.1: MySQL/H2 같은 RuleSpec 및 P0 shared fixture를 실행. 어댑터 직접 참조 없는 core와 공통 SPI, JDBC를 사용하지 않는 fake source, native SQL platform mismatch/unsupported capability 구성 오류를 테스트 |
| A13 | v0.1: sample bootRun/bootJar 실행, valid·invalid·insufficient-history fixture의 기대 rule 상태/관측값/count 확인. reload 및 invalid-config 동일 프로세스, 외부 파일 교체 검증. Docker/클라우드 없이 H2 실행 |
| A14 | v0.1: 실제 MySQL demo profile 및 MySQL integration task의 독립 실행, 외부/임의 DB seed 거부, 더미 데이터와 sample app/testkit이 production library artifact에 포함되지 않음 |
| A15 | 공통: snapshot 요구 미충족 시 ERROR, statement 명시적 허용 및 적용된 모드 기록, 동일 statement count/sample 및 판정용 데이터 precondition 또는 capability 오류, 동시 insert/delete 시 rolling 불변식 검사, raw SQL source/platform 검증, capability matrix에 native quote/type/time behavior 및 지원 조합 기록 |
| A16 | v0.2: pinned Trino/Iceberg 실제 integration fixture에서 공통 conformance, snapshot 변경/rollback/만료, query cancel 후 서버 상태/다음 query, scan budget/stats, catalog/권한/타입을 검증하고 host 독립 소비 |
| A17 | v0.3: fake native client와 실제 BigQuery job conformance로 project/dataset/location/typed params, decimal/time, 읽기 일관성, bytes limit/dry run/job id·cancel 상태, report를 검증하고 host 독립 소비 |
| A18 | 모든 릴리스: adapter 하나만 선택한 runtime classpath에 다른 driver/SDK가 포함되지 않음. consumer module 좌표 및 공개 API 호환성, 기존 adapter conformance 회귀 검증 |
| A19 | v0.1: snapshot mode에서 검증된 direct relation만 허용하고 view/raw/mixed engine/locking 또는 schema drift 미보장 케이스 오류. statement 모드와 구분된 evidence, unsupported raw 구문/쓰기 권한/동적 source config 오류 검사 |
| A20 | v0.1: pool 고갈, 느린 metadata/fetch, deadline, cancel 요청/미확정 terminal, 손상 connection 폐기 테스트. required 지원 불가능 capability의 사전 오류 및 cooperative의 실제 경계 보고 |
| A21 | 모든 릴리스: P0 schema golden fixture와 exact semantics(문자 case/accent/trailing, exact numeric precision, TZ/DST), config static source/platform/opt-in 오류의 last-known-good 유지와 동시 reload 검증 |
| A22 | 샘플: 다섯 시나리오, JSON report 및 strict exit code를 실제 packaged process에서 검증. 샘플 외부 설정 파일 갱신과 MySQL disposable seed guard 테스트 |

## 8. 추후 서비스 통합 절차

1. 라이브러리 repo를 독립적으로 빌드하고 v0.1 prerelease tag와 artifact를 생성.
2. 서비스 root Gradle build의 `includeBuild("libs/kotlin-data-expectations")`로 Git submodule checkout을 포함하거나 내부 Maven repository artifact를 사용. included build는 외부 module 좌표로 의존성을 선언한다. 실제 root build의 Gradle/Kotlin/Spring 버전과 충돌 여부를 사전 확인.
3. 검증할 플랫폼 artifact와 전용 read-only DataSource 또는 BigQuery client를 등록하고 논리 dataSource id로 연결한 외부 YAML을 제공. 서비스 내부에 RuleProvider 구현이 필요하면 등록.
4. 대표 테이블/뷰에서 모니터링만 수행하는 파일럿을 실행. 오류율, 탐지 지연, DB 부하, 정상 데이터의 오탐률, 미검증 사유를 측정.
5. 합의된 검증 품질과 부하 기준을 충족한 규칙부터 운영에 적용하고 호스트의 알림/배치 실패 정책과 연결한다.

## 9. 우선 리스크

| 리스크 | 완화 |
|---|---|
| NULL/빈 집합/분모 0 때문에 비정상 데이터를 통과 처리 | 명시적 상태와 no-data 정책, 최소 행 수 및 freshness 계약 테스트 |
| 통계 이상치 기준의 오탐·미탐 | series별 lookback과 threshold, 충분한 baseline, 실제 관측 데이터로 rule calibration, WARN 파일럿 |
| 평가 구간 필터로 이전 관측값 손실 | 동일 source에서 baseline 계산 후 target scope 적용, 경계 fixture |
| 대용량 검증이 운영 DB에 부하 | 시간 구간, 그룹/시간 인덱스, 쿼리 통합, timeout, read endpoint, 부하 측정 |
| 설정 변경 중 일부 반영 또는 오류로 검증 중단 | snapshot + hash, 원자적 교체, last-known-good 및 STALE/ERROR 보고, GitOps rollback |
| YAML custom SQL이 고비용 쿼리나 부적절한 작업 실행 | trusted config opt-in, bound values, SELECT 계정, read-only transaction, time limit |
| 배치 적재 전 조회/replica lag로 false positive | commit 후 검사, 완료된 범위, referenceTime/watermark, 적절한 DataSource |
| DB 방언과 프레임워크 버전 차이 | 공통 논리 plan·typed result·dialect, 플랫폼별 conformance와 실제 DB fixture 및 독립 소비자 빌드 |
| 동일 snapshot을 지원하지 않는 query/connector | 요구 모드 capability 검증, snapshot ref 기록, 명시적 statement 모드 및 단일 쿼리 count/sample, 미지원 상태 |
| BigQuery 비용 또는 Trino 스캔 부하 | partition/scope pushdown, native budgets/cost metrics, opt-in 환경과 제한된 권한 |
| fixture 결과를 실제 MySQL/Trino/BigQuery 지원 근거로 오인 | H2 샘플 및 fake 단위 테스트와 실제 엔진 검증을 분리, 지원 matrix gate |
| 외부 샘플 실행이 생산 DB에 영향을 주거나 배포 JAR에 섞임 | disposable demo DB, 별도 seed 계정/검증 읽기 계정, 모듈/패키지 분리 및 artifact 검증 |
| 여러 Pod의 중복 검사/알림 | host scheduler 및 deduplication, correlation/config hash 제공 |

프로젝트의 실제 운영 지연과 부하 허용치, Kotlin/Spring/MySQL의 실제 버전, 최초 검증 대상과 대표 이상 사례는 파일럿 통합 전 확인한다. 현재 계획은 이 정보가 확정되기 전 범용 라이브러리 개발을 시작할 수 있는 수준으로 구성했다.
