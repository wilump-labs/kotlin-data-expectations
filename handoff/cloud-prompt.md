# Kotlin Data Expectations 후속 작업 인계 프롬프트

작업 저장소: GitHub `wilump-labs/kotlin-data-expectations`
기준 브랜치: `codex/v0.1`
작업 경로: 클라우드 세션에서 해당 브랜치를 checkout한 프로젝트 루트

## 목적과 실행 순서

최종 설계 계획의 v0.1 구현은 현재 존재하며, MySQL/H2 실제 통합 테스트와 샘플 앱 및 문서 예제 실행을 완료한 상태다. 그러나 독립 acceptance verifier는 v0.1 구현·릴리스 빌드는 PASS, 전체 계획의 수용 기준 충족 증거는 PARTIAL로 판정했다.

이번 세션의 목표는 아래 순서로 진행하는 것이다.

1. v0.1의 남은 검증 항목을 보완하고 필요한 구현 결함을 함께 수정한다.
2. 별도의 독립적인 code reviewer 및 verifier 에이전트를 통해 최종 리뷰를 수행한다. 중요한 지적을 수정하고 회귀 검증 및 재검토를 반복한다.
3. v0.1의 소프트웨어 검증 완료 조건이 충족되면 최종 설계 계획의 v0.2 Trino/Iceberg 어댑터 구현을 진행한다. 검증되지 않은 v0.1 계약을 새 어댑터에 전파하지 않는다.
4. v0.2에서도 실제 Trino/Iceberg 통합 테스트, 실행 가능한 예제 및 독립 리뷰까지 진행한다. BigQuery 구현은 v0.3으로 남긴다.

명확한 기존 계획에 맞춰 자율적으로 작업하고 수용 조건이 충족되지 않은 상태에서 완료를 선언하지 않는다. 필요한 경우 Codex native subagents를 파일/모듈 책임별로 활용한다. 구현 에이전트와 최종 리뷰/검증 에이전트는 분리한다.

## 먼저 확인해야 하는 파일

- 최종 설계/수용 기준: `handoff/2026-12-20-kotlin-data-expectations.md`
- 설계 적대적 리뷰 기록: `handoff/2026-12-20-kotlin-data-expectations-review.md`
- v0.1 실제 구현 검증/독립 리뷰 기록: `handoff/2026-12-20-kotlin-data-expectations-v0.1-verification.md`
- 사용 가이드: `README.md`, `docs/examples/README.md`, `docs/examples/all-rules-h2.yaml`
- 공유 실제 엔진 검증: `testkit/src/main/kotlin/io/github/kdataexpectations/testkit/Conformance.kt`
- 샘플: `examples/demo-app`, `examples/fixtures`
- 독립 소비자 검증: `verification/consumer-smoke`
- CI 및 공개 API baseline: `.github/workflows/ci.yml`, 각 `expectations-*/api/*.api`

원본 구현과 인계 자료는 이 브랜치의 초기 v0.1 커밋에 함께 저장된다. 클라우드에서 시작할 때 `settings.gradle.kts`, `expectations-core`, `expectations-mysql`, `expectations-h2`, `examples/demo-app` 및 `handoff/` 문서가 실제 존재하는지 먼저 확인한다. 이 브랜치의 전체 소스가 포함된 checkout인지 확인한다. 소스가 비어 있거나 다른 버전이면 재구현을 시작하기 전에 `codex/v0.1` 브랜치를 확보한다. 기존 구현을 삭제하거나 새로 스캐폴딩하지 않는다. 사용자가 요청하지 않은 원격 push, release tag 및 외부 배포는 수행하지 않는다.

## 유지해야 하는 제품 계약

- dbt-expectations/Great Expectations의 개념을 Kotlin/JVM·SQL에 적용한 범용 라이브러리다. 특정 회사/서비스를 개발 배경으로 소스 코드/README에 기록하지 않는다.
- Java 17 compile target, Kotlin 2.1.21, Gradle 8.12, Spring Boot 3.5.7이 현재 고정 버전이다. 실제 테스트 대상은 H2 2.3.232 / MySQL 8.0.43, 8.4.4이다.
- `expectations-core`, `expectations-sql`, `expectations-jdbc`, `expectations-mysql`, `expectations-h2`, `expectations-yaml`, `expectations-spring-boot`, `testkit`, `examples/demo-app`의 의존 방향을 유지한다. core는 Spring/DB driver/native cloud SDK를 참조하지 않는다.
- 외부 YAML이 첫 번째 규칙 정의 인터페이스다. EKS ConfigMap 디렉터리 마운트 기반 yaml reload, 후보 전체 검증 후 원자적 교체, 마지막 정상 설정 유지 및 STALE/ERROR 보고, 실행 중 immutable snapshot pin을 유지한다.
- 테이블/뷰/parameterized SELECT, 데이터 적재 완료 후 및 주기 호출, 구조화된 report(PASS/WARN/FAIL/ERROR/SKIPPED), 호스트의 명시적 실패/알림 정책을 유지한다.
- 17개 P0 내장 규칙, time-series rolling/previous-period, YAML custom SELECT(`unexpected_rows`) 및 등록형 Kotlin `RuleProvider`/`NativeQueryPlan` 확장을 유지한다.
- MySQL InnoDB/H2 embedded native base table만 snapshot 모드를 지원하며 뷰/불투명 native SQL/미지원 target에는 명시적 statement 모드 또는 capability ERROR를 반환한다. H2 DDL metadata 변화는 SCHEMA_CHANGED 오류로 처리한다.
- 데이터 정확성을 해칠 수 있는 NULL/no-data/type/precision/zone 처리를 명시한다. DB-side 집계를 사용하고 불필요한 원본 데이터 대량 전송을 피한다. 샘플 기본 비활성, opt-in projection과 최대 20행을 준수한다.
- JDBC의 일반 DataSource는 cooperative deadline만 지원한다. required deadline을 사실상 보장할 수 없으면 실행 전 오류를 반환한다. pool abort/eviction 실패 시 일반 close로 재사용 pool에 반환하지 않는다.

## 현재 v0.1에서 확보한 검증 근거

- 최종 JUnit XML 45 tests, 0 failure/error/skip. 실제 H2 native 2.3.232와 MySQL 8.0.43 및 8.4.4 Testcontainers 통합 테스트 통과.
- Java 17/21, 7개 library ABI check, Maven local artifact 및 Gradle composite build 독립 소비·driver 의존성 격리 검증 통과.
- H2 샘플 bootJar 5개 시나리오, strict exit 0/2/1, 외부 YAML 변경 검증 통과. MySQL 8.4.4 Compose 별도 샘플의 실제 packaged JAR 실행 및 기대 결과 확인.
- `docs/examples/all-rules-h2.yaml`의 실제 H2 샘플 실행에서 19개 검사 / 17개 타입 / ERROR 0건. 정상 및 이상 fixture 확인.
- 독립 코드 리뷰에서 실제 재현된 native SQL dollar-quote 우회, 이름 shadowing, linked H2 snapshot, DECIMAL false PASS, 설정 활성화, pool disposal 등의 결함을 수정했다. 이후 실제 H2 동일 스키마 DROP/CREATE snapshot 오류와 MySQL MDL DDL lock 회귀도 보완했다.
- 100,000-row fixture/3,600-row scoped window에 대해 세 엔진의 count/uniqueness/rolling query EXPLAIN 및 elapsed 기록을 확보했다. 임의 운영 SLA 성능을 확정한 것은 아니다.

이전 세션의 테스트 로그 및 build 디렉터리는 Git 저장소에 포함되지 않는다. 인계 검증 문서의 결과를 이전 실행 증거로 참고하고 클라우드에서 다시 실행하여 fresh evidence를 확보한다.

## Phase 1: v0.1 검증 보완 (필수)

최종 계획의 A1–A15, A18–A22를 다시 감사한다. A16~A17은 각각 v0.2/v0.3의 별도 release gate이다. 아래 잔여 항목을 실제 코드와 현재 테스트 기준으로 구체적인 누락 matrix로 만든 후, 테스트 및 필요 구현을 수정한다.

### 1. P0 규칙의 의미론·실제 엔진 경계

- 모든 내장 rule type에 대해 PASS/FAIL/ERROR/SKIPPED 사용 의미에 맞는 정상, 위반, 경계, empty/no-data 및 NULL-policy fixture를 표로 매핑한다. 이미 실제 엔진에서 검증한 케이스는 재사용한다.
- 부족한 사례(정확한 비교 경계, null/empty 분모·tolerance, group/duplicate, sort key, 잘못된 스키마/SQL/타입 오류, native query scope 등)를 MySQL/H2 공통 testkit과 엔진별 테스트에서 추가한다.
- 문자 case/accent/후행 공백 및 DECIMAL 정밀도/overflow, 2^53 경계와 음수/반복 평균, zero baseline/이력 부족/기간 그룹 누락·제한 샘플의 결과 단위를 실제 엔진에서 검증한다.
- **DST는 실제 DB로도 검증**한다. IANA zone의 봄 gap 및 가을 overlap(예: America/New_York)을 UTC Instant로 고정해 실제 MySQL/H2 테이블에 적재하고 일/시간 bucket의 [from,to), 23/25시간 day, repeated hour의 예상 누락 count를 검증한다. UTC local DATETIME/TIMESTAMP와 zoned/absolute TIMESTAMP, precision 정책의 기대 동작을 명시한다.
- static config 오류 source/rule/type/duplicate id/platform/raw opt-in/필수 scope는 last-known-good 활성화를 보호하고, 실행 중 config pin이 유지됨을 검증한다. 기존 검증 결과 및 구현을 점검하고 부족한 실제 엔진·configuration 회귀만 추가한다.

### 2. 연결/실행 실패와 deadline 검증

- 실제 엔진의 query timeout·취소·정리 및 다음 validation 성공을 검증한다.
- pool 고갈/연결 acquisition timeout, 느린 metadata, 느린 result fetch, driver/network exception, cancellation 요청 및 unconfirmed terminal, 손상 connection abort/eviction 및 오류 코드·보고서의 올바른 상태를 각각 검증한다.
- 실제 지원되는 대표 pool(예: 테스트 전용 HikariCP)을 활용할 수 있으며 필요한 의존성은 테스트 전용으로 제한한다. 재현용 controlled proxy와 실제 MySQL/H2 driver 테스트를 결합하고, proxy 테스트를 실제 서버의 동작 보장으로 오인하지 않는다.
- H2/Trino/MySQL 등 드라이버 또는 서버에서 확인 불가한 hard deadline/terminal cancellation은 capability 제한으로 명시하고 필요한 경우 fail-closed report를 확인한다. 강제 프로세스/상태 제어로 환경의 다른 작업을 방해하지 않는다.

### 3. metric query 효율과 성능 검증

- 기존 10만 행 EXPLAIN/timing과 한 규칙당 query count를 기준으로 동일 source/dataset/scope/parameter/snapshot에서 합칠 수 있는 aggregate(예: COUNT/NULL count/MIN/MAX/SUM/AVG)를 검토한다.
- 호환 가능한 metric 묶음을 SQL 집계 한 번으로 실행하는 최적화를 실제 구현·테스트한다. raw SQL, 다른 scope, 샘플, 비호환 타입/그룹 또는 오류 격리가 필요한 연산은 개별 실행한다. 최적화 전후 결과 값/상태/실패 단위가 정확히 동일하고 DB query count가 감소하는지 테스트한다. 무리한 추상화나 plan 의미 변경을 피한다.
- 대표 fixture에서 query count, 반환 행 수, EXPLAIN, 반복 측정 p50/p95, timeout/cost evidence를 기록한다. SQL이 실제 사용하는 인덱스/스캔도 확인한다.
- 실제 서비스 workload/replica/허용 지연/부하 예산은 아직 제공되지 않았다. 합의되지 않은 수치를 운영 SLA로 주장하지 말고, 재현 가능 benchmark와 제한된 테스트 환경의 합리적인 검증 목표를 명시한다. 운영 파일럿에서 확정해야 하는 기준만 별도로 구분하여 문서화한다.

### 4. v0.1 최종 검증 및 독립 리뷰 gate

아래 명령을 현재 코드에서 실제로 실행하고 결과를 기록한다. API 변경이 필요한 경우 사유를 확인한 뒤에만 `apiDump` 및 baseline 변경을 수행한다.

```bash
./gradlew check build apiCheck publishToMavenLocal
./gradlew :expectations-mysql:integrationTest :expectations-h2:test
./gradlew check -PtestJavaVersion=21
./gradlew :examples:demo-app:packagedSmokeTest
./gradlew -p verification/consumer-smoke run verifyIsolation
./gradlew -p verification/consumer-smoke -PuseComposite=true run verifyIsolation
```

- 실제 MySQL Docker Compose demo와 packaged JAR을 실행한다. 예제의 H2 YAML도 실제로 실행한다(정상 및 의도된 이상 fixture). 테스트 성공 시 전용 demo 컨테이너/테스트 리소스를 정리하되 다른 서비스의 Docker 자원에는 영향 주지 않는다.
- 클라우드에서 제공되는 Docker/container runtime과 네트워크를 먼저 확인하고 지원되는 방식으로 Testcontainers를 실행한다. 클라우드 환경에서 Docker를 사용할 수 없다면 허용 가능한 실제 DB/테스트 실행 환경을 확보한다. Docker 부재를 H2 테스트로 대체하고 MySQL 완료를 주장하지 않는다.
- 구체적인 수용 기준별 PASS/미지원/미검증/외부 조건 필요를 evidence와 연결한다. 가능한 미검증 항목을 해결한 뒤 새로운 검토 에이전트를 두 개의 독립 역할(적대적 코드 리뷰 + 수용 기준 검증)로 배정한다.
- 발견한 재현 가능한 결함은 targeted regression을 작성하고 수정한 후 unit/integration/packaged/ABI/독립 소비 테스트를 재실행한다. 두 리뷰 결과가 중요 결함 없음 및 구현/필수 수용 기준 PASS로 수렴할 때까지 진행한다.
- 실제 운영 workload 수치처럼 외부 정보가 필수인 일은 검증된 소프트웨어 계약과 구분해 설명한다. 미지원 플랫폼/driver capability를 회피성 PASS로 표기하지 않는다. 검증 기록은 `handoff/` 또는 프로젝트 내 검증 문서 경로의 후속 verification report에 저장하고, README/docs에는 확인된 사용법과 보장 범위를 유지한다.

## Phase 2: v0.2 Trino/Iceberg (Phase 1 종료 후)

최종 설계 계획의 단계 6 및 A16 기준에 따라 실행한다. 사전에 Trino JDBC/Iceberg connector 공식 문서와 실제 pinned driver/server/catalog/object storage 버전 호환성을 다시 확인한다. Iceberg는 테이블 형식, Trino는 실행 엔진으로 모델링한다.

- `expectations-trino` 모듈, adapter factory/registry, catalog.schema.table, typed binding 및 normalized result metadata, Trino dialect를 구현한다. 기존 core/SQL 논리 규칙을 재사용하며 JDBC driver가 다른 adapter의 소비 의존성에 유입되지 않도록 한다.
- 독립 실행 context, metadata 권한, session timezone, Trino query deadline 및 cancellation, query id/scan statistics, 명시적 scan budget capability를 구현·검증한다. timeout 후 server-side query 종료 확인과 결과 상태를 구별하고 검증 불가 지원 범위를 명시한다.
- Iceberg structured relation의 권위 있는 current snapshot/head를 식별하고 `FOR VERSION AS OF`로 pin한다. 최신 생성 시각만으로 snapshot을 정하지 않는다. rollback, branch/tag 정책, expired snapshot, schema evolution, 권한 및 쓰기 동시 변경을 실제 fixture에서 검증한다. 여러 table/connector의 원자적 snapshot을 일반화하지 않는다.
- 조회 전용 native SQL은 플랫폼 지정 및 per-source opt-in, 읽기 권한, 지원 가능한 syntax, exact count/sample 및 rolling precondition 일치 규칙을 유지한다. opaque query/view가 동일 snapshot을 보장할 수 없으면 statement 모드 또는 명시적 오류로 처리한다.
- Docker/Testcontainers 기반 pinned Trino + Iceberg catalog + S3 호환 object storage 실제 통합 fixture를 구축한다. 실제 Iceberg table 생성/적재/갱신 후 shared P0 conformance로 검증한다. fake/mocked 결과와 actual connector 증거를 분리한다.
- shared row/uniqueness/temporal/freshness/rolling/custom/native SQL 및 portable scalar 타입, 정확한 decimal/zone, snapshot 일관성, 장애·metastore 권한·scan 통계/EXPLAIN 테스트를 포함한다. 미지원 조합은 문서 및 capability error로 확인한다.
- 실제 실행 가능한 Trino/Iceberg 샘플 및 dummy fixture를 별도 예제 경로/모듈에 추가하고, `docs/examples`에 YAML syntax, catalog/schema 설정, Docker 실행, scope/snapshot/권한 예제 및 support matrix를 자세히 갱신한다.
- MySQL/H2 회귀와 Java 17/21, 소비 artifact/composite, ABI baseline 및 다른 adapter driver isolation을 다시 검증한다. CI에 실제 `:expectations-trino:integrationTest` gate를 이름과 pinned 버전으로 명시한다.
- 최종 구현 검증 후 별도 독립 code reviewer/verifier를 통해 검토, 결함 수정, fresh test, 재검토까지 완료한다.

## 완료 보고 형식

각 Phase별 변경 파일/모듈, 실제 명령/엔진 버전, 테스트 수와 failure/skip, 대표 query count/elapsed/EXPLAIN, 샘플 실행 결과, 독립 리뷰 판정 및 발견 결함의 수정 근거, 문서 경로, 아직 검증할 수 없는 운영 환경 조건을 정리한다. 계획만 수정하거나 성공 근거 없이 지원을 선언하지 않는다. 사용자에게는 한국어로 보고한다.
