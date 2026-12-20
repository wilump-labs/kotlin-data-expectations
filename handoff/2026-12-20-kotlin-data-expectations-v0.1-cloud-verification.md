# Kotlin Data Expectations v0.1 Cloud 후속 검증

기준은 `codex/v0.1`의 `15b0d5384e30b8ace3709ef593bb8736a9af6f8b`이다. 이전 검증 기록과 이번 Cloud 실행 결과를 구분한다. [최종 설계](2026-12-20-kotlin-data-expectations.md) · [이전 검증 기록](2026-12-20-kotlin-data-expectations-v0.1-verification.md)

## 검증 환경

Gradle 8.12, Kotlin 2.1.21, JVM compile target 17, Temurin 17.0.18, OpenJDK 21.0.13, Spring Boot 3.5.7을 사용했다. 실제 데이터베이스는 embedded H2 2.3.232와 MySQL 8.0.43 및 8.4.4이며 MySQL Connector/J는 8.4.0이다.

Cloud의 JVM은 세션 HTTPS 프록시와 기본 시스템 trust store를 사용했다. Docker 29.9.2의 rootless 포트 할당 충돌은 이 세션에서 `TESTCONTAINERS_RYUK_DISABLED=true`로 처리했다. 테스트의 명시적인 컨테이너 종료와 전용 Compose 프로젝트 정리를 확인한다. Compose의 MySQL 컨테이너가 읽을 수 있도록 초기화 SQL의 동일한 복사본을 읽기 전용 마운트했다.

## v0.1 변경

- `expectations-core`의 Validator는 suite 시간 예산이 소진된 이후에도 앞선 규칙에서 확인한 실행 중단 오류를 보존한다. 별도 회귀 테스트에서 이전 코드는 `CANCEL_UNCONFIRMED`를 `TIMEOUT`으로 덮었다.
- `expectations-jdbc`는 메타데이터와 fetch의 협력적 제한을 확인하고, 획득 이후 JDBC timeout·연결 장애를 분류한다. 취소 터미널 상태가 미확정이면 검증에 사용한 연결을 폐기해야 한다. H2는 같은 물리 연결이 풀로 돌아갈 때 쿼리 제한의 기존 밀리초 값을 복구한다.
- 호환 가능한 scalar 지표는 동일한 관계·범위·파라미터와 snapshot에서 한 DB 집계로 실행한다. 이 기능을 제공하는 adapter 및 provider가 선택적으로 구현할 수 있도록 core에 두 확장 인터페이스와 결과 매핑 타입을 추가하고 SQL compiler의 배치 컴파일을 추가했다. 기존 호출을 유지하는 API baseline 변경이다.
- 실제 엔진 공통 fixture에 P0 경계값, DST, aggregate batch 결과 비교를 추가했다. H2 테스트에서 HikariCP 6.3.3을 사용하고 MySQL 통합 테스트에서 fixture 소유 세션의 끊김과 명시적 취소를 확인한다.
- 외부 YAML의 후보 구성이 다른 suite에서 정적 검사에 실패할 때, 현재 suite가 이전 구성 해시와 기존 규칙으로 계속 실행되는지 실제 H2로 검증한다.
- 보고서에는 실제 적용된 실패 허용치, NULL·데이터 부족 정책 및 판정 근거를 남긴다. 외부 YAML을 경로에서 원자적으로 교체하는 동안 이미 진행 중인 호출이 기존 규칙을 유지하는지 확인한다.

## 실행 예제

| 실행 | 관측 결과 |
| --- | --- |
| H2 `:examples:demo-app:packagedSmokeTest` | 다섯 시나리오와 JSON golden 결과, strict 및 실행 오류 종료 코드 0/2/1 |
| H2 packaged JAR, 사용자 외부 YAML의 `reload`와 `invalid-config` | `WARN → PASS`에서 해시 변경. `PASS → ERROR(stale) → PASS`에서 활성 해시 유지. 외부 파일과 JSON 출력 확인 |
| H2 packaged JAR, `docs/examples/all-rules-h2.yaml` | `valid` 19 PASS, `invalid` 9 PASS·8 FAIL·2 WARN. 두 경우 모두 17개 규칙 타입, 19개 검사, 0 ERROR, 종료 코드 0 |
| MySQL 8.4.4 Compose, `bootRun` 및 packaged JAR | 두 실행 결과 일치. 3 PASS·1 WARN·7 FAIL·0 ERROR, 종료 코드 0. rolling 편차 20% 및 위반 2건 |
| MySQL 8.4.4 seed guard | 외부 JDBC URL 및 일회용 DB marker 불일치에서 각각 종료 코드 1. fixture 테이블 생성 없음 |
| 라이브러리 JAR 검사 | 7개 JAR에 샘플 앱, testkit 및 fixture 리소스 미포함 |

## 수용 기준별 검증 근거

| 기준 | 코드 및 실행 증거 |
| --- | --- |
| A1 | `verifyDatasetContracts`가 테이블·뷰·바인딩된 SELECT에 같은 범위의 suite를 실행하고 누락된 열, 스키마 및 SQL 오류를 구분한다. |
| A2 | `verifyStandard`, `verifyRuleMatrix`, `verifyRowAndAggregateContracts`, `TemporalConformance`가 17개 규칙의 결과 단위와 유효·위반·빈 결과 및 NULL 경계를 검증한다. metadata 규칙은 컬럼 존재가 기준이고 NULL 분모는 행 규칙에 적용한다. |
| A3 | `verifyTimeSeries`, `verifyAnomalyEdges`, `verifyAnomalyContracts`에 scope 이전 이력, 음수와 반복 평균, 0 기준, 누락 그룹, 동률·NULL·중복 정렬 키, 정밀도 및 완료 기간 경계가 있다. |
| A4 | `ExternalProviderTest`와 데모 reload는 외부 YAML로 임계치, 규칙 인스턴스와 custom SELECT를 바꾸고 Kotlin `RuleProvider`를 실행한다. |
| A5 | `YamlConfigTest`, `StaticConfigReloadTest`가 잘못된 후보에서 STALE/ERROR, 사용 해시, 전체 활성화 거부와 병행 실행 pin을 확인한다. |
| A6 | `ValidatorTest` 및 패키지 JSON이 상태, 관측·기대와 정책, run ID·suite ID·해시, `requireSuccessful` 허용 옵션을 검사한다. |
| A7 | SELECT 전용 계정, bound parameter, SQL 정책, 제한 표본을 실제 엔진 fixture와 compiler 계약 테스트로 확인한다. |
| A8 | 실제 MySQL 쿼리 timeout, 연결 단절과 취소 뒤의 서버 상태 및 다음 검사, snapshot에서의 count/sample 일관성을 확인한다. |
| A9 | Spring 없는 독립 H2 소비자와 demo-app의 적재 직후·주기 호출 경로 및 호스트 report handler를 실행한다. |
| A10 | MySQL 8.0.43·8.4.4 통합 테스트, Maven local 및 composite 포함 빌드를 실행한다. |
| A11 | `MetricBatching`에서 실제 쿼리 수·반환 행·반복 지연과 EXPLAIN을 기록한다. 운영 workload budget은 외부 조건이다. |
| A12 | 공통 P0 엔진 fixture, non-JDBC fake adapter, native 플랫폼 및 capability 오류 검증이 있다. |
| A13 | 두 H2 앱 실행 경로, 세 가지 데이터 fixture, reload/stale, 외부 YAML 경로 교체를 검증한다. |
| A14 | MySQL Compose 앱과 두 서버 통합 테스트, disposable seed guard 및 7개 JAR의 fixture 격리를 검증한다. |
| A15 | snapshot/statement 지원 조합, 표본과 집계 불변식, rolling 중 동시 변경, native 플랫폼 및 범위 정책을 공통 엔진 테스트로 검증한다. |
| A18 | 두 소비 경로의 adapter driver 격리, 공개 API baseline, MySQL/H2 conformance를 검증한다. |
| A19 | MySQL InnoDB 및 H2 native 테이블의 snapshot, view·raw·MyISAM·H2 linked 거부, MySQL MDL 및 H2 schema 변경을 확인한다. |
| A20 | HikariCP 고갈, 느린 metadata/fetch 프록시, 실제 driver timeout·단절·취소, 미확정 터미널과 물리 폐기, required deadline 거부를 구분해 검증한다. |
| A21 | 실제 H2/MySQL 문자열·DECIMAL·DST fixture와 전체 규칙 YAML, 정적 오류에서의 마지막 정상 구성 및 동시 pin을 검증한다. |
| A22 | 패키지 JAR의 다섯 시나리오, machine-readable JSON, strict 종료 코드, 사용자 외부 파일 및 MySQL seed guard를 실행한다. |

## P0 실제 엔진 fixture

| 규칙 | 정상·위반 및 오류 경계 | 빈 입력·NULL |
| --- | --- | --- |
| `column_exists` | 존재 PASS, 누락 FAIL | 빈 테이블에서도 metadata 평가 |
| `required_columns` | 정확한 컬럼 목록 PASS, 누락 수만큼 위반 | 빈 테이블에서도 metadata 평가 |
| `row_count_between` | 정확한 경계와 범위 위반 | 0을 정상적인 관측값으로 비교 |
| `grouped_row_count_between` | 위반 그룹 수와 그룹별 허용치 | NULL 키를 그룹화하고 빈 그룹 집합은 SKIPPED |
| `not_null` | NULL 행 수, 2/8 허용 경계 및 WARN/FAIL | 빈 입력 SKIPPED |
| `null_ratio_between` | 정확한 2/8 경계, 소수 하한·상한과 0/2 | 전체 NULL은 1, 빈 입력 SKIPPED |
| `values_between` | 포함·제외 경계, 정확한 문자열·DECIMAL, 잘못된 타입 ERROR | NULL ignore/fail, 평가 대상 0 및 빈 입력 |
| `values_in_set` | 대소문자·악센트·후행 공백 | NULL ignore/fail, 빈 입력 SKIPPED |
| `column_pair_comparison` | UTF-8 및 MySQL native 문자 비교 | NULL 정책, 빈 입력 SKIPPED |
| `unique` | 중복 행·그룹·초과 행 수 | NULL ignore/fail, 빈 입력 SKIPPED |
| `compound_unique` | 복합 키별 중복 행 수 | NULL ignore/fail, 빈 입력 SKIPPED |
| `aggregate_between` | COUNT/MIN/MAX/SUM/AVG, scalar/그룹 단위, 정확한 평균, overflow ERROR | COUNT는 0 평가, NULL 집계는 SKIPPED |
| `freshness` | 시각과 미래 허용치 양쪽의 1μs 경계 | NULL 제외, 빈 입력과 미래 데이터만 있으면 FAIL |
| `required_time_buckets` | 반개방 범위, DST 23/25시간 및 반복 시간 | 비어 있으면 누락 버킷 수, NULL 시각은 버킷을 채우지 못함 |
| `rolling_mean_deviation` | 방향·소수 임계값·정렬 키, 중복/NULL 정렬 키 ERROR, 동시 insert/delete | 이력 부족, 0 기준, NULL 관측값 정책 |
| `previous_period_change` | 기간·방향·정확한 이전 집계·누락 그룹 | 0 기준 및 NULL 그룹 키·집계, 빈 입력 SKIPPED/FAIL |
| `unexpected_rows` | 바인딩된 SELECT 0 PASS, 위반 총수와 제한 표본, 잘못된 SQL/플랫폼 ERROR | 빈 결과는 PASS, NULL 의미는 SELECT에서 정의 |

## 빌드 및 실제 엔진 결과

| 명령 | 결과 |
| --- | --- |
| `./gradlew check build apiCheck publishToMavenLocal` | Java 17 빌드와 7개 라이브러리 API 검사 통과 |
| `./gradlew :expectations-mysql:integrationTest :expectations-h2:test` | MySQL 8.0.43 및 8.4.4 통합과 H2 2.3.232 통과 |
| `./gradlew check -PtestJavaVersion=21` | 54 tests, 실패·오류·스킵 0 |
| `./gradlew :examples:demo-app:packagedSmokeTest` | 5개 시나리오 및 strict·실행 오류 종료 코드 |
| `./gradlew -p verification/consumer-smoke run verifyIsolation` | Maven local에서 실제 독립 소비 및 드라이버 격리 |
| `./gradlew -p verification/consumer-smoke -PuseComposite=true run verifyIsolation` | Gradle included build에서 실제 독립 소비 및 드라이버 격리 |

Java 17의 통합 결과는 MySQL 두 버전을 포함하여 56 tests, 실패·오류·스킵 0이다. JUnit XML에는 두 MySQL 이미지가 별도 케이스로 기록되어 있다. A20의 느린 메타데이터/셀 조회는 제어 프록시로 시간을 재현했다. HikariCP의 한 연결 풀 고갈, 물리 세션 제거·교체, H2 `QUERY_TIMEOUT`의 0ms·1,250ms 복구는 실제 풀을 사용했다. MySQL fixture는 실행 중 취소 후 서버에서 해당 쿼리의 종료와 연결 폐기를 관찰했다. JDBC 취소 보고서는 확인 가능한 터미널 상태를 보수적으로 표시한다.

## 집계 쿼리 측정

100,000행에서 3,600행의 동일 시간 범위를 검사했다. `MetricBatching.verify`는 세 번 예열하고 개별 실행과 배치를 번갈아 각각 15번 호출한다. 시간은 connection 및 metadata 비용을 포함한 전체 검증이다. DB 검증 쿼리 및 반환 행은 세 엔진 모두 각각 **9 → 1**이다. 예산은 기본 전체 120초, 개별 SQL 30초이고 측정 중 timeout은 없었다.

| 실제 엔진 | 개별 p50 / p95 (ms) | 배치 p50 / p95 (ms) |
| --- | ---: | ---: |
| H2 2.3.232 | 35.03 / 48.45 | 7.16 / 23.02 |
| MySQL 8.0.43 | 270.04 / 535.71 | 55.07 / 175.57 |
| MySQL 8.4.4 | 373.27 / 643.62 | 57.27 / 98.76 |

최종 실행의 H2 EXPLAIN에서 개별 count와 배치 모두 `perf_time_idx` 시간 범위를 사용했다. MySQL의 최종 두 실행은 이 인덱스를 후보로 기록하고 `type=ALL` 스캔을 선택했다. 별도 실제 엔진 반복 실행에서는 두 MySQL 버전 모두 `perf_time_idx` 범위 스캔과 예상 3,600행을 기록했다. 이 fixture에서 옵티마이저의 실행 계획과 예상 행 수는 실행마다 달랐다. SQL 계획과 전체 측정은 실제 엔진 JUnit XML의 `PERF` 및 `METRIC_BATCH` 출력에 있다.

## 독립 검토 및 최종 판정

- 코드 리뷰는 실제 H2에서 NULL 비율과 rolling의 소수 곱셈이 정수로 추론돼 잘못 통과하는 문제를 재현했다. 명시적으로 DECIMAL 타입을 적용하고 실제 엔진 회귀를 확인했다. JDBC가 예산 만료 후 동일 행의 다음 셀을 읽지 않고 취소하는 수정과 H2 세션 복구를 재검토한 결과 남은 코드 지적이 없다. 판정은 **PASS**이다.
- 수용 기준 검증자는 Java 17·21 JUnit XML, MySQL/H2 실제 엔진 버전과 시나리오, 최종 JAR의 JSON, 7개 라이브러리의 Java 17 class 버전 및 fixture 격리, 두 독립 소비 경로를 확인했다. A6 보고서 근거, 파일 교체와 설정 pin, 동시 rolling snapshot 사례의 보완 이후 A1–A15 및 A18–A22의 소프트웨어 검증은 **PASS**이다.
- 최종 실행의 XML, 로그와 JSON은 Cloud 작업공간 `build/cloud-tools/verification-v01-final`에 있다. 마지막 JDBC 코드 변경 이후 Java 17 빌드·API·Maven local 게시와 독립 소비를 다시 통과했다.

## 운영 파일럿에서 확인할 항목

운영 replica 및 데이터 분포, 동시 호출 수, 허용 지연과 DB 부하 예산은 소비 환경에서 확정해야 한다. 위 지연 측정은 합성 fixture에서 관측한 값이다. 일반 JDBC DataSource에서 강제 deadline은 `UNSUPPORTED_CAPABILITY`로 거부하며, pool과 driver에 따른 협력적 취소 범위가 적용된다. ConfigMap의 파일 교체와 실행 중 설정 pin은 자동화 테스트 범위이고, 운영 EKS의 전파 시간은 해당 클러스터에서 측정한다.
