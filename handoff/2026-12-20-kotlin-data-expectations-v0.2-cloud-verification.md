# Kotlin Data Expectations v0.2 Cloud 검증

v0.1의 통합 검증과 두 독립 검토가 PASS에 도달한 뒤 Trino/Iceberg 작업을 시작했다. [v0.1 Cloud 검증](2026-12-20-kotlin-data-expectations-v0.1-cloud-verification.md) · [설계의 A16](2026-12-20-kotlin-data-expectations.md#검증-체크리스트)

## 버전과 실제 환경

Trino coordinator 및 JDBC 477, Apache Iceberg REST fixture 1.10.0, S3 호환 실제 object store SeaweedFS 4.05, 버킷 초기화용 AWS CLI 2.27.41을 고정했다. JDBC 477의 실행 요구사항은 Java 11 이상이며 라이브러리의 Java 17 compile target은 이 드라이버에서 사용할 수 있다. [Trino JDBC 477](https://github.com/trinodb/trino/blob/477/docs/src/main/sphinx/client/jdbc.md) · [Trino Iceberg connector](https://github.com/trinodb/trino/blob/477/docs/src/main/sphinx/connector/iceberg.md) · [SeaweedFS 4.05](https://github.com/seaweedfs/seaweedfs/blob/4.05/README.md)

Compose fixture에서 Iceberg 스키마·테이블 생성, 두 행 적재와 읽기, 정확한 DECIMAL 합계, `main` BRANCH 메타데이터, Parquet object 경로와 `system.jdbc.tables` 조회를 실제로 확인했다. 조회 전용 fixture 사용자의 INSERT와 권한이 없는 사용자의 SELECT는 거부됐다.

Trino 477 기본 산술에서 `DECIMAL(38,9)` 곱셈이 scale을 줄여 검사 경계가 달라지는 경우를 실제로 재현했다. fixture의 `deprecated.legacy-arithmetic-decimal-operators=true` 설정으로 정밀도를 유지하며, 해당 연산을 요구하는 portable 규칙은 실제 SQL capability 검사에서 정밀도를 확인한다. [Trino 477 릴리스 노트](https://github.com/trinodb/trino/blob/477/docs/src/main/sphinx/release/release-477.md)

## 어댑터와 사용 예제

`expectations-trino`는 `catalog.schema.table`을 검증하고, 권한이 있는 Iceberg base table에서 `$refs`의 `main` BRANCH ID를 읽어 `FOR VERSION AS OF`로 고정한다. 같은 run의 metadata와 규칙 쿼리에 해당 snapshot을 사용한다. 일반 table/view 및 opt-in native SELECT는 statement 모드를 사용한다. Trino 세션과 시간대는 검증 연결에 한정된다. 정확히 표현 가능한 UTC 로컬 및 절대 시각과 DECIMAL 경계는 실제 JDBC 바인딩을 사용한다.

규칙 보고서에는 Trino coordinator query ID가 기록되고 query observer는 확인된 상태와 읽은 바이트 및 처리 행 수를 제공한다. 소스에 scan threshold가 요청되면 coordinator에 설정된 제한을 검증하고, 노출되는 실제 scan 바이트를 비교한다. 서버 관측을 토대로 취소 상태를 확인할 수 있다. 일반 `DataSource`에서 강제 deadline을 요구하면 capability 오류가 발생한다.

`examples:trino-iceberg:installDist`로 만든 배포본을 Java 17에서 실제 Compose에 연결했다. 전용 Iceberg 스키마에 더미 데이터 8행을 적재했다. snapshot suite와 바인딩된 statement suite가 모두 coordinator query ID를 반환했다. `valid`는 6 PASS, 외부 YAML `invalid`는 3 PASS·3 FAIL·0 ERROR로 둘 다 종료 코드 0이었다. 이상 데이터에서 범위·rolling·native 규칙이 각각 위반 1건을 보고했고, rolling 편차는 40%, native 샘플은 지정한 두 컬럼의 한 행이었다. 이 작은 fixture에서 각 쿼리는 실제 입력 바이트 647 및 처리 행 8을 보고했다. [Trino 실행 예제](../examples/trino-iceberg/README.md)

## A16 검증 항목

| 범위 | 실제 엔진에 적용한 검증 |
| --- | --- |
| 공통 P0 | 17개 타입 fixture에서 구조화된 Iceberg 조회, 바인딩된 SELECT, view, Kotlin custom provider, 표본 상한, 정확한 중복 rolling precondition을 실행한다. 잘못된 플랫폼과 미설정 native opt-in은 오류이다. |
| 스냅샷 | 새 쓰기 이후에도 기존 pin의 행 수를 유지하고, 최신 생성 snapshot과 다른 rollback head를 고른다. REST API로 생성한 branch/tag는 별도 참조이며 `main`이 선택된다. 스키마 변경 뒤 기존 pin의 컬럼과 만료된 버전의 오류를 확인한다. |
| 권한 및 메타데이터 장애 | SELECT 전용과 카탈로그 접근 거부 principal, 실제 REST로 전달하는 gateway의 metadata HTTP 403, fixture 전용 REST 카탈로그 중단을 확인한다. |
| 정밀도와 UTC | 2^53을 넘는 9자리 소수 경계, 6자리 절대·로컬 시각의 `[from,to)` 비교와 샘플, DATE/BOOLEAN 값을 검증한다. JDBC가 절삭할 수 있는 12자리 native timestamp 값은 변환 전에 지원 범위 오류로 처리한다. |
| 실행과 취소 | 실제 coordinator 상태를 보는 별도 연결로 활동 중 취소, 1초 서버 timeout, 종료 확인과 이후 검증 성공을 확인한다. 확인 한계에 도달한 상태는 `CANCEL_UNCONFIRMED`로 표현한다. |
| 물리 입력과 비용 | 5,000행 Iceberg 단일 집계를 실제로 실행하고 `EXPLAIN (TYPE IO)`, query ID, 처리 행 및 물리 입력을 기록한다. 설정된 1바이트 threshold를 초과했을 때의 오류와 필요한 세션 정책의 사전 거부를 확인한다. |
| 소비자와 호환성 | 실제 Trino 독립 artifact·composite 소비와 query ID, MySQL/H2/Trino driver 격리, 8개 라이브러리 ABI 검사 및 Java 17 class target을 확인한다. |

## 최종 실행 결과

| 명령 또는 검증 | 결과 |
| --- | --- |
| `./gradlew check build apiCheck publishToMavenLocal :examples:trino-iceberg:installDist` | Java 17 compat, 8개 API baseline, Maven local 게시와 앱 배포본 빌드 PASS |
| `./gradlew :expectations-trino:integrationTest` | 실제 Testcontainers Trino/Iceberg/SeaweedFS의 8개 테스트 PASS. 실제 REST metadata HTTP 403용 Nginx는 1.28.0-alpine이다. |
| `./gradlew :expectations-mysql:integrationTest :expectations-h2:test` | MySQL 8.0.43·8.4.4 및 H2 2.3.232, 12 tests PASS |
| `./gradlew check -PtestJavaVersion=21` | 59 tests PASS |
| `./gradlew :examples:demo-app:packagedSmokeTest` 및 MySQL 8.4.4 Compose packaged JAR | H2 golden package PASS. MySQL 앱 종료 0, 3 PASS·1 WARN·7 의도된 FAIL·0 ERROR |
| Trino 설치형 예제 `seed`, `valid`, `invalid` | 세 실행 종료 0, 내장·외부 YAML의 결과가 일치하는 golden 계약 PASS |
| `./gradlew -p verification/consumer-smoke run runTrino verifyIsolation` | Maven local artifact를 통해 실제 H2 및 Trino 477 확인, driver 격리 PASS |
| `./gradlew -p verification/consumer-smoke -PuseComposite=true run runTrino verifyIsolation` | composite 의존성으로 실제 H2 및 Trino 477 확인, driver 격리 PASS |

Java 17의 전체 XML 집계는 테스트 69건이며 Java 21은 59건이다. 두 집계 모두 실패·오류·스킵은 0건이다. Java 17 classfile major 61, Maven local에 게시된 8개 JAR과 빌드 JAR의 동일한 내용, production artifact의 testkit 및 예제 fixture 격리도 확인했다. CI에 고정 버전의 `trino-iceberg-conformance` job을 추가했다.

최종 관리형 실제 엔진 테스트에서 Iceberg 5,000행에 대한 scalar 집계의 물리 입력은 17,080바이트, 처리 행은 5,000행이었다. `EXPLAIN (TYPE IO)`는 입력으로 Iceberg `scan_values`와 예상 5,000행, 출력으로 scalar 1행을 표시했다. 예제 배포본의 독립 재실행은 정상 약 5.48초, 이상 약 7.97초였다. 두 실행의 각 6개 쿼리에서 query ID와 647바이트·8행이 확인됐다. 이 수치는 테스트 fixture의 관측값이다.

## 독립 검토 및 판정

- 코드 리뷰는 초기 JDBC 설정 실패 후 손상 연결 폐기, 실패·취소의 서버 상태 확인, native timestamp의 정밀도 제한, custom provider가 위임한 소수 연산의 capability 검사를 재검토했다. 수정 이후 코드 검토 결과는 **PASS**이다.
- 수용 기준 검증자는 관리형 Trino 통합 XML, 이전 엔진 회귀, 실제 설치형 예제의 독립 실행, API·artifact 및 두 소비 경로를 확인했다. v0.2의 A16 소프트웨어 수용 기준은 **PASS**이다.
- Cloud 최종 로그와 XML은 `build/cloud-tools/verification-v02-final`에 있다. Java 21·이전 엔진 결과와 독립 예제 증거는 `build/cloud-tools/verification-v02`에 있다.

일반 JDBC 실행 시간과 scan threshold는 협력적 제한이다. 실제 cluster의 workload, 쿼리 권한, 인증, 임계치와 모니터링용 접근 정책은 운영 환경 설정에 따른다. Snapshot은 직접 참조하는 단일 Iceberg 테이블의 `main` 범위이다. Branch/tag 선택, 여러 relation의 일괄 snapshot, view와 opaque SELECT의 snapshot 요청에는 제한된 capability가 적용된다.
