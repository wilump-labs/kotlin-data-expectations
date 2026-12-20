# Kotlin Data Expectations 개정 계획 검토 기록

2026-12-20

대상 [개정 개발 계획서](./2026-12-20-kotlin-data-expectations.md)

## 검토 결과

| 검토 | 검토 주체 | 초회 | 재검토 | 최종 |
|---|---|---|---|---|
| 적대적 설계 검토 | 독립 Critic agent | REVISE | REVISE (statement-mode precondition 일관성 1개) | **APPROVED** |
| 요구사항·수용 기준 독립 검증 | 별도 Verifier agent | PASS (경미한 재현성 보완) | PASS | **PASS** |

두 검토 에이전트는 계획서 작성 주체와 독립적으로 검토했으며 각자의 결과를 보고했다. 작성 주체가 검토 의견을 반영한 뒤 다시 검토했다. 적대적 검토자는 최종 수정안을 읽고 모든 기존 중요 이슈가 해결되었고 남은 blocking issue가 없다고 판정했다.

## 적대적 검토의 실제 개선 사항

| 중요도 | 최초 또는 재검토 발견 사항 | 계획서의 반영 |
|---|---|---|
| Blocking | 불투명한 SQL/임의 view 및 혼합 storage engine에서 snapshot 보장 불가 | 3.1.2, 5장의 snapshot mode를 검증 가능한 직접 relation 및 compiler-generated SELECT로 제한. statement mode 별도. schema drift 및 동시 갱신 fixture |
| Blocking | P0 규칙의 입력, 비교 경계, count 및 NULL/no-data 계약 불명확 | 4.1~4.2에 rule schema table, 완결된 경계, 허용치, time bucket/DST, zero baseline 명세와 golden fixture |
| High | JDBC 가정/타입·실행 결과·cardinality·취소 계약의 결여 | 3.1에 typed RulePlan, ResultShape, ExecutionHandle, capability 및 async non-JDBC fake spike와 외부 소비 fixture |
| High | acquisition/network/fetch 시간과 driver 취소 불확실성 | 5장에 required/cooperative deadline, 남은 시간, cancel terminal 상태, pool dispose 및 장애 fixture |
| High | 원자적 설정 활성화 전에 source/adapter/native SQL 설정 호환성 미검증 | 3.3에 정적 source/capability/platform/security gate 검증과 last-known-good 유지. DB 동적 오류와 구분 |
| High | 사용자 정의 SQL의 읽기 제한 및 플랫폼 scope 부족 | 5장에 source별 opt-in, 지원 SELECT 구문 검사, native plan 공통 gate, 최소 권한, platform-specific SQL |
| High | 플랫폼 간 portable 규칙의 문자열·시간·숫자 의미론 차이 | 4.1, 5.2에 명시적 portable/native 선택과 타입·case/accent/trailing·precision·DST fixture |
| High | Iceberg snapshot의 실제 current head와 최근 생성 snapshot 혼동 | 5.1에 authoritative ref/head 확인, rollback/branch/만료/schema 검증 |
| High | BigQuery job timeout/재제출 및 suite 비용 예약 불명확 | 5.1에 caller-generated job id, 위치, terminal/비용 미확정 예약 유지, 재제출 억제, dry-run 및 per-job cap |
| Medium | 샘플 DB seeding 및 별도 프로세스 실행 검증 강화 필요 | 6장에 H2/로컬 MySQL 전용 seed, 외부 파일, JSON/strict exit code, packaged smoke 및 CI job |
| Medium | 실제 엔진 지원 선언 및 미검증 상태 구분 부족 | 7장에 플랫폼별 필수 CI와 supported/unsupported/unverified 구분, artifact/ABI/consumer 검증 |
| Blocking (재검토) | statement mode의 rolling key precheck와 metric query 간 동시 갱신으로 오류 미검출 가능 | 3.1, 3.1.2, A15에 모든 판정용 데이터 precondition과 계산의 snapshot/statement 일치, 동시 insert/delete fixture 및 미지원 오류 |
| Minor (재검토) | snapshot/statement count-sample 문장 불일치, rolling 허용치와 SKIPPED 집계 충돌 | 4.2, 5장, A8에 pinned snapshot에서만 분리 쿼리, 명시적 tolerance/status 순위와 혼합 golden fixture |

## 독립 검증의 요구사항 추적

| 요구사항 | 계획 근거 |
|---|---|
| 미래 H2/Trino/Iceberg/BigQuery 지원과 모듈 확장 | 2.5, 3장, 5.1, 단계 1/6/7, A12/A15–A18 |
| 실행할 수 있는 별도 앱 및 더미 데이터 | 6장, 단계 4/5, A13/A14/A22 |
| EKS 외부 YAML 및 무재빌드 갱신 | 3.3, 단계 2/4, A4/A5/A21 |
| 직접 조회 기반 시계열 이상 탐지와 도메인 custom rule | 4장, 단계 2/3, A2/A3/A4 |
| 결과 반환, 적재 직후/주기 호출 | 3.1, 5장의 Spring 통합, A6/A9 |
| 실제 플랫폼에서의 지원 근거 | 5.1, 7.1 CI, A10/A16/A17/A18 |

Verifier의 재현성 보완 사항인 insufficient-history 실행 명령, JSON/strict/config 옵션, EKS manifest 파일 경로, Trino/BigQuery 통합 테스트 task 및 필수 release gate를 반영했다. 마지막 snapshot 표현 정합성도 수정했다.

## 검증 범위

이번 판정은 설계 및 구현 계획에 대한 것이다. 실행 가능한 애플리케이션, fixture, 실제 database/client 통합 테스트 및 성능 결과는 계획에 포함된 구현·검증 단계에서 산출해야 한다. Trino/Iceberg 및 BigQuery 지원 선언은 각각 v0.2 및 v0.3 단계의 실제 엔진 conformance 통과를 조건으로 한다. BigQuery 실제 테스트는 별도의 환경/비용 제한 설정이 필요하다.
