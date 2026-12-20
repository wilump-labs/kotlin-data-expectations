# Kotlin Data Expectations v0.1 구현 검증 기록

작성일 2026-12-20. 작업 브랜치 `codex/v0.1`.

## 산출물

- 7개 library artifact 및 testkit, 별도의 `examples/demo-app` Spring Boot 실행 모듈.
- 17개 P0 내장 Expectation, MySQL/H2 adapter, YAML loader/atomic reload, 외부 Kotlin RuleProvider 및 플랫폼 지정 NativeQueryPlan.
- 독립 소비 빌드 `verification/consumer-smoke`, binary compatibility API baseline(`api/*.api`), GitHub Actions 검증 workflow.
- 사용 가이드 `docs/examples/README.md` 및 실행 가능한 `docs/examples/all-rules-h2.yaml`.

## 실제 명령과 관측 결과

| 명령/검증 | 결과 |
|---|---|
| `./gradlew check build apiCheck publishToMavenLocal :examples:demo-app:packagedSmokeTest :expectations-mysql:integrationTest --max-workers=4` | BUILD SUCCESSFUL, 74 tasks. Kotlin/JVM compile, 7개 ABI check, package, Maven local publish, H2, MySQL 2종, demo bootJar/process smoke |
| `./gradlew check -PtestJavaVersion=21 --max-workers=4` | BUILD SUCCESSFUL. Java 17 compile target 유지; Java 21 test launcher 사용 |
| `./gradlew -p verification/consumer-smoke run verifyIsolation` | 실제 Maven local 소비 및 dependency isolation PASS |
| `./gradlew -p verification/consumer-smoke -PuseComposite=true run verifyIsolation` | 실제 Gradle included build 소비 및 dependency isolation PASS |
| MySQL Compose 8.4.4에서 bootRun, packaged JAR `--spring.profiles.active=mysql --demo.scenario=invalid` | exit 0. daily WARN, rolling 20% 편차 2건, quality·coverage FAIL, zero-history PASS |
| H2 packaged JAR 다섯 demo scenario, strict valid/invalid/error exit | pass. strict 결과 0/2/1, external YAML 변경 및 stale config 복구 |
| H2 packaged JAR + `docs/examples/all-rules-h2.yaml`, valid/invalid | 19 checks, 17 rule types. valid 전체 PASS, invalid 의도된 FAIL 포함, query dataset PASS, ERROR 0. exit 0 |

최종 JUnit XML 집계 **45 tests, 0 failures, 0 errors, 0 skipped**. 각 integration test는 shared conformance의 복수 규칙·오류·snapshot/statement 검증을 수행한다. Testcontainers의 실제 MySQL 8.0.43, 8.4.4, H2 2.3.232를 실행했다. Docker Compose 데모의 disposable DB는 테스트 후 종료했다.

### 성능 측정

동일한 100,000-row synthetic fixture에서 3,600행 시간 구간을 검사했다. 실제 query SQL의 EXPLAIN과 검증 elapsed를 측정했으며 각 규칙은 하나의 validation query를 실행했다. metadata 및 connection/session operation 비용은 validation query count와 별개이다.

| 엔진 | row_count_between | unique | rolling_mean_deviation |
|---|---:|---:|---:|
| H2 2.3.232 | 18ms | 34ms | 446ms |
| MySQL 8.0.43 | 86ms | 62ms | 760ms |
| MySQL 8.4.4 | 127ms | 54ms | 784ms |

EXPLAIN 및 측정 출력은 `expectations-h2/build/test-results/test` 및 `expectations-mysql/build/test-results/integrationTest` XML에 포함되어 있다. 실제 운영 workload에서의 SLO, 인덱스/검사 주기 및 부하 예산은 소비 서비스에서 별도 측정한다.

## 독립 코드 리뷰

독립 code-reviewer는 실제 DB로 SQL 게이트 및 잘못된 검증 통과를 재현하고 REQUEST CHANGES를 판정했다. 아래 결함 수정 후 그 리뷰어가 재검토하여 대부분의 중요 문제의 해결을 확인했고 손상된 pooled connection 처리에 대한 마지막 보완을 요청했다. 해당 보완은 별도 independent verifier가 수정 내용 및 red/green 테스트를 검토해 해결되었음을 확인했다.

| 발견 | 조치와 확인 |
|---|---|
| H2 dollar-quoted 문자열을 사용한 native SELECT gate 우회 | bare dollar 문법 거부, compiler policy 회귀 테스트 |
| Bucket 경계 컬럼 이름 shadowing 및 이전 기간 내부 alias 충돌 | source/expected qualifier 및 내부 alias를 고정, 실제 엔진 충돌 fixture |
| H2 외부 linked table이 BASE TABLE로 분류되어 snapshot 허용 | MEMORY/CACHED만 검증, linked table 실제 테스트 |
| H2 동일 스키마 DROP/CREATE 후 snapshot이 잘못된 relation을 읽음 | embedded adapter의 table identity 및 metadata modification guard; 실제 red/green DDL regression. MySQL에서는 실제 metadata lock regression |
| exact DECIMAL 비교 시 Double로 bind되어 >2^53 값이 잘못 통과 | portable approximation 거부 및 정확 타입/scale 판정, 실제 MySQL/H2 fixture |
| 잘못된 scope 조합의 YAML이 활성 config로 승격 | provider별 suite-level static 검증, 외부 YAML 추가/invalid scope → last-known-good 테스트 |
| Native provider의 target scope 오표기 및 extension boundary 부재 | 명시적 NativeQueryPlan, typed/named binding, 실제 외부 YAML provider H2 테스트 |
| suite deadline 리셋·취소/객체 폐기 불확실 | 남은 시간 전달, cooperative evidence, required 미지원 오류, actual timeout/recovery 및 acquisition proxy 테스트 |
| pooled connection abort/eviction 실패 시 정상 close로 풀 반환 위험 | 확인되지 않은 abort/eviction에서 close 금지, RESOURCE_ERROR. proxy regression 4개 통과(수정 전 3건 재현). 독립 verifier가 수정 확인 |
| Spring 기본 registry 및 Java21, package-smoke gate 미흡 | 조건부 default/override tests, Java21 test launcher, packaged MySQL CI gate와 실행 검증 |

독립 acceptance verifier는 최초 구현 검증에서 계획의 일부 심화 regression gate가 미검증이라고 평가했다. 이후 실제 snapshot sample 동시 변경, rolling key precondition, 음수/반복 평균·zero baseline, 기간 그룹 누락, 정상/빈 P0 matrix, active run 설정 pin, ABI, DDL race, pool disposal, Java 21, 별도 소비 빌드, 외부 YAML·strict package 및 세 규칙 성능 측정을 추가하고 테스트를 실행했다.

독립 verifier의 최종 판정은 구현 기능과 릴리스 빌드에 대해 PASS이며, 원 계획의 전체 수용 기준 증거는 PARTIAL이다. 실제 엔진/샘플 실행을 포함해 주요 구현 기능에 대한 통과 증거를 확보했고, 전체 규칙 입력 조합과 DST 실엔진 coverage, metric query 통합 최적화·운영 workload budget, 특정 pool의 slow metadata/fetch 및 server-side cancellation 확인은 남아 있다.

## 보장 범위 및 검증 한계

- v0.1 지원 대상은 위에 표시한 MySQL/H2이며 Trino/Iceberg, BigQuery는 계획된 후속 릴리스이다.
- embedded H2의 native base table만 snapshot을 사용하고, 검증 중 테이블 DDL은 오류로 처리한다. views, opaque SQL, linked/remote 대상은 statement 모드로만 검사한다.
- 일반 JDBC DataSource의 실행 시간 정책은 cooperative 모드이다. hard deadline을 요구할 때 이를 보장하지 못하는 adapter는 실행 전 오류를 반환한다. 실제 pool별 강제 eviction은 호스트 callback이 담당한다.
- 모든 지원 타입의 실제 SQL, snapshot, SQL bind/권한 및 대표 경계·오류 fixture는 실행했다. 전체 엔진 설정·모든 입력 조합, 특정 운영 pool의 slow metadata/fetch·장애 네트워크, 실제 운영 환경의 시간대/부하 및 SLA는 별도 검증 대상이다.
- EKS YAML/ConfigMap 예제와 동일 프로세스 파일 교체는 로컬에서 검증했다. 실제 EKS 배포는 수행하지 않았다.
- 독립 reviewer 검토 및 Kotlin compile/ABI/자동 테스트를 수행했고, 별도의 repo 전용 lint tool은 도입하지 않았다. 이 검증을 기록한 시점에는 원격 push/release tag를 생성하지 않은 상태였다.
