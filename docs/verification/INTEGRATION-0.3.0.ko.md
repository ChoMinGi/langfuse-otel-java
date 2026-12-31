# 0.3.0-SNAPSHOT 로컬 통합 검증

> 아래 결과는 통합 커밋 `1e39b42` 기준이다. 이후 [Boot 3 전이 의존성 보완 결과](BOOT3-DEPENDENCIES.ko.md)에서 단독 Starter와 실제 앱의 검사 결과를 구분했다.

2026년 12월 26일 macOS arm64에서 검증했다. 브랜치는 `feat/0.3.0-boot3-boot4`이며 실험 커밋 `35c208e`에서 분리했다. 0.2.5 RC.2 원본 `5c54190`과 기존 실험 브랜치는 그대로 보존했다. 공개 릴리스 전에는 아래 의존성 검사 결과와 실제 Langfuse 수집 검증을 확인해야 한다.

## 애플리케이션에 적용하기

| 환경 | io.github.chomingi 아티팩트 | 적용 방식 |
| --- | --- | --- |
| Java 11 이상 | `langfuse-otel-core` | Spring 의존성 없이 자체 SDK 또는 외부 SDK 사용 |
| Boot 3.5.16 | `langfuse-otel-spring-boot-starter` | 기존 모드 유지. 호스트 OTel과 함께 보내려면 `additional` 명시 |
| Boot 4.2.1 | `langfuse-otel-spring-boot4-starter` | 기본 `auto`는 인증 정보가 완전하면 `additional`, 없으면 `external` 선택 |

두 Starter 중 애플리케이션 버전에 맞는 하나를 선택한다. 공용 모듈 `langfuse-otel-spring-autoconfigure`는 자동으로 따라온다. Boot 3에서 추가 전송을 쓰려면 애플리케이션이 Actuator와 Micrometer OTel 브리지를 제공해야 한다. Boot 4 Starter는 두 의존성을 포함한다. LangChain4j의 네이티브 관측에는 공급자 버전에 맞는 `langchain4j-observation`이 필요하다.

```yaml
langfuse:
  otel-mode: additional
  host: ${LANGFUSE_HOST}
  public-key: ${LANGFUSE_PUBLIC_KEY}
  secret-key: ${LANGFUSE_SECRET_KEY}
  allowed-models: gpt-4o-mini
  follow-late-parents: true
```

Bearer 인증은 `public-key` 대신 `project-id`를 쓴다. `additional`을 직접 선택하면 인증 정보나 Boot 관리 추적기가 누락됐을 때 시작 단계에서 오류가 난다. 기존 Collector가 Langfuse로 전송한다면 `external`을 사용한다. 직접 지정한 동일 OTLP 주소는 차단하지만 Collector 내부 경로를 알아낼 수는 없다.

## 실제 전송에서 확인한 것

실험용 Starter를 빼고 격리된 Maven 저장소에 설치한 제품 JAR을 사용했다. 실제 프레임워크의 OpenAI 클라이언트가 로컬 HTTP 모의 서버를 호출했다. APM과 Langfuse 수신 경로를 나눠 OTLP protobuf 본문을 파싱하고, 인증 헤더와 ID를 대조했다.

| 시나리오 | 결과 |
| --- | --- |
| Spring AI 채팅 1회 | APM 4개, Langfuse 모델과 부모 2개. 모델 1개에 입력 11, 출력 7토큰. 공통 ID 일치 |
| 부모가 다음 배치에 도착 | 모델은 첫 배치에서 즉시 전달. 추적을 켜면 다음 배치에서 부모 1개 추가, 끄면 모델만 전달 |
| LangChain4j 공식 Starter | 호출 1회, generation 1개, 입력 4, 출력 5토큰. 기존 리스너가 있으면 중복 등록하지 않음 |
| 두 프레임워크를 함께 호출 | SDK 1개, trace 1개, 모델 2개. 입력 15, 출력 12토큰. 동일 빈 이름 충돌은 우리 Starter를 제거해도 재현돼 LangChain4j 모델에 별도 이름을 지정 |
| Langfuse 수신 경로의 HTTP 400 | 첫 배치 거절 후 다음 배치 정상 수신. APM은 두 배치 모두 수신. 거절된 배치는 재전송하지 않음 |
| 호스트 루트 샘플링 0 | `additional` 전송 0건. `standalone`에서는 두 버전 모두 독립 SDK 직접 스팬 1개와 모델 1개 수신 |
| 호스트 기본 샘플링 | 고정된 루트 ID 10,000개 중 두 Boot 버전 모두 976개 선택. 모델 호출 수와 무관한 샘플러 검사 |

Boot 3 독립 모드에서는 샘플링된 모델 스팬이 현재 컨텍스트에 올라간다. 부모의 결정을 따르는 호스트가 채팅과 HTTP 자식 스팬 2개를 기록했다. 최초 테스트에서 호스트 수신 0개를 예상했으나 실제 부모 연결을 확인하고, 루트가 제외되는지와 각 자식이 모델로 연결되는지를 검사하도록 수정했다. Boot 4 독립 모드는 호스트의 현재 컨텍스트를 바꾸지 않아 같은 조건에서 APM 수신은 0건이었다.

추가 전송은 호스트의 샘플링 결정을 따르며 원본 APM 스팬을 수정하지 않는다. 임의 이름, 프롬프트, 응답, 상태 설명, 리소스 태그, 이벤트, 링크, trace state를 복사하지 않는다. 모델명은 허용 목록에 있을 때만 보낸다. 전체 종료 스팬을 최대 2,048개까지 대기시키며 배치당 최대 512개를 필터링한다. 배치 사이에는 누락된 로컬 부모의 trace ID, span ID와 최초 관측 시각만 최대 4,096건 저장한다. 60초가 지난 항목은 다음 배치 처리 시 제외하고 종료 시 정리한다. 이미 전송이 끝난 과거 배치나 원격 부모는 복원할 수 없다. 포화, 샘플링, 전송 장애 시 유실될 수 있다.

Boot 4의 범위는 네이티브 관측과 Core 연동이다. Boot 3 전용 모델 데코레이터, 애너테이션, 요청 필터, OpenAI 도구 호출의 누적 토큰 보정 기능은 이식하지 않았다. `additional`은 호스트가 보고한 수치를 사용한다. 혼용 테스트에서 확인한 합계는 모든 도구 호출이나 재시도의 중복 제거를 보장하지 않는다.

## 회귀 검증

| 검증 단위 | 통과 | 스킵 |
| --- | ---: | ---: |
| Java 11 Core 단독 | 200 | 1 |
| Java 17 전체, Spring AI 1.0.9, LangChain4j 1.0.0 | 584 | 8 |
| Java 17 전체, Spring AI 1.1.8, LangChain4j 1.18.0 | 587 | 5 |
| Java 21 전체, Spring AI 1.0.9, LangChain4j 1.0.0 | 584 | 8 |
| Java 21 전체, Spring AI 1.1.8, LangChain4j 1.18.0 | 587 | 5 |
| 기존 소비자 6개 조합 | 14 | 0 |
| 제품 JAR 소비자 22개 조합 | 98 | 0 |
| Core 사전 검증 | 23 | 2 |
| 독립 SDK 장애와 복구 검증 | 10 | 1 |

각 행은 독립 실행 결과다. 동일 테스트를 여러 버전에서 반복했다. 전체 빌드의 스킵은 실제 인증과 프레임워크 버전별 조건을 포함한다. 사전 검증에서는 라이브 테스트 2개, 장애 검증에서는 별도 부하 측정 1개가 제외됐다. 기존 예제 3개는 컴파일과 패키징을 확인했다.

소비자 검증은 Java 17과 21에서 Boot 3.5.16 + Spring AI 1.0.9 및 1.1.8, Boot 4.2.1 + Spring AI 2.1.1, LangChain4j 공급자 Starter 1.25.0-beta35를 사용했다. 98개 중 4개는 우리 라이브러리 없이 같은 빈 충돌이 발생하는지 확인한 대조군이다. Boot 4 Starter만 설치했을 때 나타난 OTel 1.68과 1.69 혼용을 수정하고, BOM 없이 전송기와 SDK가 1.68.0으로 일치하는지 확인했다. 변경 후 Boot 4 소비자 34개와 모듈 테스트를 재실행했다. 최종 빌드와 실제 검증한 JAR 네 개의 SHA-256이 일치했다.

사전 검증의 예전 테스트는 종료된 스팬에서도 마스킹 함수가 호출되기를 기대했다. 이전 후보에서도 같은 실패를 재현했다. #81이 정한 동작에 따라 활성 스팬에서는 한 번 마스킹하고 종료된 스팬에서는 문자열 변환과 마스킹 모두 건너뛰는지 확인했다.

## 배포 전에 남은 확인

- 0.2.4 대비 Core와 Boot 3의 japicmp 소스 및 바이너리 호환성 검사를 통과했다. 새 두 모듈에는 비교할 이전 아티팩트가 없다. 네 모듈 모두 의존성 버전 수렴, 커버리지 기준, SpotBugs, 라이선스 검사를 통과했다.
- 2026년 12월 26일 로컬 Trivy DB로 전체 CycloneDX SBOM을 검사했다. 이전 검증본 `e57c80d`와 동일하게 Critical 2건과 High 2건이 남았다. 전체 의존성 스캔 결과이며 개별 앱에서의 취약점 도달 여부는 확인하지 않았다.
- Docker 소켓 접근이 거부돼 이번 빌드의 실제 Langfuse 저장과 API 재조회는 실행하지 못했다. 실서비스 키, 유료 모델, 원격 CI는 사용하지 않았다. 푸시와 배포도 하지 않았다.

| 스캔 항목 | 버전 | 식별자 | 단독 의존성 테스트 |
| --- | --- | --- | --- |
| spring-boot-autoconfigure | 3.5.16 | CVE-2026-59414, Critical | Boot 3 Starter 런타임에 포함 |
| spring-boot-actuator-autoconfigure | 3.5.16 | CVE-2026-59414, Critical | Boot 3 Starter 단독 런타임에는 없음 |
| spring-beans | 6.2.19 | CVE-2026-59282, High | Boot 3 Starter 런타임에 포함 |
| spring-web | 6.2.19 | CVE-2026-47889, High | Boot 3 Starter 단독 런타임에는 없음 |

[설정 가이드](../spring-boot.md#boot-3-and-4-in-030) / [소비자 재현 절차](../../consumer-tests/dual-spring/README.md) / [테스트 집계](0.3.0/regression.tsv) / [수신 결과](0.3.0/observations.tsv) / [검증한 JAR 해시](0.3.0/artifacts.sha256)
