# Boot 3 WebFlux 세션 격리 검증

2026년 12월 28일에 원본 RC.1 `28221be`와 수정본 `6ef1ae2`를 비교했다. 검사 정책은 `427bc95`로 동일하다. 수정본은 로컬 전용 Maven 저장소에서 기존 `0.3.0-rc.1` 좌표로 빌드했다. 네 모듈 중 Boot 3 Starter JAR만 바뀌었다.

**필터가 유발하던 세션 조회와 만료 쿠키는 사라졌다. 배포 판정은 여전히 `REVIEW_REQUIRED`다.** 이 문서는 승인 기록으로 사용할 수 없다.

## 재현과 변경점

기존 필터에서 세션 ID 수집을 켜고 유효하지 않은 세션 쿠키를 보내면 앱이 세션을 쓰지 않아도 세션 관리자가 쿠키를 만료시키는 응답을 보냈다. 사용자 ID만 켜도 인증 정보 조회가 지연된 환경에서는 같은 현상이 발생했다. 두 경우 모두 수정 전 실패와 수정 후 통과를 확인했다.

수정본은 `getSession()`과 `getPrincipal()`을 호출하지 않는다. 기존 WebFlux 사용자는 각 수집 옵션을 켜고 앞선 필터에서 서버가 확인한 분석용 ID를 전달해야 한다. 누락된 값은 내보내지 않는다. [설정과 예제](../spring-boot.md#boot-3-request-filters)를 참고한다. Servlet은 그대로다.

## 설치한 JAR 비교

| 항목 | 원본 | 수정본 |
| --- | ---: | ---: |
| 세션 생성, 조회, 저장소 접근, 쿠키를 비교한 27개 조건 중 필터 없는 앱과 다른 경우 | 9 | 0 |
| 지연 인증을 포함한 16개 조건 중 필터 없는 앱과 다른 경우 | 8 | 0 |
| 두 옵션과 속성의 누락, 공백, 타입 오류, 정상값 조합 | 해당 없음 | 64개 모두 통과 |
| 인메모리 어댑터에서 만료된 쿠키를 보낸 15개 요청 중 앱 의도와 무관한 만료 응답 | 7 | 0 |

위 수치는 대조군이 포함된 조건 수다. 인증은 세션을 조회하는 지연 공급자로 모사했다. 별도로 Spring 6.2.19의 `ReactorHttpHandlerAdapter`, 실제 `DefaultWebSessionManager`, 모의 전송 계층과 Netty 쿠키 코덱으로 버전별 35개 조건을 확인했다. 앱이 세션을 쓰지 않는 25개 요청에서 수정본의 세션과 인증 구독, 쿠키 변경은 모두 0회였다. 나머지 10개 요청에서는 앱이 직접 세션을 생성하고 조회할 수 있었다.

로컬 포트 바인딩이 거부돼 실제 HTTP 서버와 Jetty 12 Core는 검증하지 않았다. 앱이 직접 설정하는 응답 쿠키에는 [Spring의 SameSite 문제](https://spring.io/security/cve-2026-47889/)가 여전히 적용될 수 있다.

## 회귀 검사

| 대상 | 통과 | 건너뜀 |
| --- | ---: | ---: |
| Java 11 Core | 200 | 1 |
| Java 17과 21 각각, Spring AI 1.0.9와 LangChain4j 1.0.0 | 593 | 8 |
| Java 17과 21 각각, Spring AI 1.1.8과 LangChain4j 1.18.0 | 596 | 5 |
| Boot 3과 4 소비자 및 대조군 22회 | 98 | 0 |
| 기존 Core, Spring AI, LangChain4j 소비자 6회 | 14 | 0 |

최종 실행에서 실패와 오류는 없었다. 실제 Langfuse 연동 5개를 이번에 실행하지 않았다. 기본 조합은 LangChain4j 버전 조건에 따라 3개를 추가로 건너뛰었다. Core 단독 실행은 인증 연동 1개를 건너뛰었다. 예제 세 개는 테스트를 생략하고 빌드했다.

기존 SSE 취소 테스트는 자동 사용자 ID에 의존해 첫 실행에서 실패했다. 서버가 전달한 사용자와 세션 ID가 모두 스팬에 남고 부분 응답은 기록되지 않도록 검증을 보강했다. 관련 테스트 24개, Boot 3 전이 의존성 검사, API 호환성 검사와 SBOM 정책 테스트 18개가 통과했다. 네 모듈의 SpotBugs 결과는 0건이며 변경한 필터의 18줄과 분기 12개가 모두 실행됐음을 JaCoCo로 확인했다.

## 잔여 위험과 검토 범위

Trivy 0.72.0과 2026년 12월 28일 10시 20분 KST에 갱신된 DB를 사용했다. 원본과 수정본의 전체 SBOM에서 같은 네 항목이 검출됐다. 네 소비자 런타임에는 해당 패키지와 버전 조합이 없고 High와 Critical도 0건이다. 배포 JAR의 클래스 161개에서 관련 매처나 바인더, Jetty 응답 구현의 직접 참조 또는 내장 Spring 클래스가 발견되지 않았다.

| 대상 | 등급 | 검토 결과 |
| --- | --- | --- |
| Boot 3.5.16 autoconfigure | Critical | [CVE-2026-59414](https://spring.io/security/cve-2026-59414/) 관련 `PathRequest` 규칙을 Starter가 만들지 않는다. |
| Boot 3.5.16 actuator-autoconfigure | Critical | 같은 CVE의 `EndpointRequest` 규칙을 만들지 않는다. 두 웹 앱의 기본 노출 엔드포인트는 전후 모두 health뿐이었다. |
| Spring Beans 6.2.19 | High | [CVE-2026-59282](https://spring.io/security/cve-2026-59282/)의 전제인 외부 경로 입력과 자동 확장 리스트를 결합한 바인딩을 확인하지 못했다. |
| Spring Web 6.2.19 | High | [CVE-2026-47889](https://spring.io/security/cve-2026-47889/) 관련 관측 필터가 먼저 세션을 조회하던 경로를 제거했다. Jetty를 쓰는 앱은 별도 점검이 필요하다. |

Starter 추가 전후의 High와 Critical 목록은 패키지, 버전, CVE, 등급까지 같았다. MVC와 Actuator 조합은 양쪽 각 8건, WebFlux와 Actuator 조합은 각 7건이었다. Spring AI 예제는 각 10건, Ollama 예제는 각 6건, LangChain4j 예제는 각 7건이었다. 이 표본에는 Jetty와 Spring Security가 없다. 다른 호스트의 안전성을 보장할 수 없다.

**전체 빌드에만 남은 네 항목은 이번 네 JAR에 한해 기한부 예외를 검토할 수 있다. 앱과 예제는 제외한다. 관리자가 수용할 경우 검토일부터 최대 7일을 제안한다. 만료 전에 [호스트 패치 안내](../../SECURITY.md#boot-3-host-dependencies-in-030-rc1)와 지원 버전을 다시 확인하고, 호환성 기준을 올릴 수 있으면 갱신한 뒤 다섯 SBOM을 다시 검사한다. 버전, JAR, 의존성 또는 탐지 목록이 바뀌면 다시 검토한다. 런타임 High 또는 Critical은 예외 없이 차단한다.

- Boot 3 Starter SHA-256은 `cf922f16a69a6c86c08f5238fe38fd0f0eb6727c7f47e7651202598ccde57b93`다.
- 검토 대상 식별값은 `b906b8a09f157309accbfd7c9483ee1e56be2425fbeeebe5d27b0cb6fd79dddf`다.
- 정식 0.3.0은 별도 빌드와 [릴리스 검토 절차](../../RELEASING.md#review-the-five-dependency-scans)가 필요하다. 승인값, 태그, 외부 배포는 생성하지 않았다.
