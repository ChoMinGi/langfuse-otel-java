# 0.3.1 보안 패치 검증

2026년 12월 29일에 공개 0.3.0(`be8a490`)과 보안 변경만 담은 로컬 0.3.1을 비교했다.
0.3.1의 전체 SBOM과 네 모듈의 단독 런타임 검사가 모두 `PASS`였다.
0.3.0의 한시 승인과 별개로 예외 승인 값을 비운 상태에서 검사했다.
**Boot 3 앱이 기존 Spring 버전을 유지하면 앱에는 경고가 남는다.**

## 라이브러리 검사

Trivy 0.72.0과 2026년 12월 29일 01시 15분 UTC 데이터베이스를 사용했다.
공개본의 전체 SBOM을 다시 스캔해 Critical 2건과 High 2건을 재현했다.
선택 의존성과 provided 의존성을 포함하고 테스트 전용 의존성을 제외하는
기존 CycloneDX 1.6 설정을 유지했다. 같은 CVE가 두 패키지에 있으면 두 건으로 센다.

| 0.3.0에서 검출된 패키지 | 0.3.0 | 0.3.1 전체 SBOM | Spring 공지 |
| --- | --- | --- | --- |
| spring-boot-autoconfigure | 3.5.16 | 4.2.1 | [CVE-2026-59414](https://spring.io/security/cve-2026-59414/) |
| spring-boot-actuator-autoconfigure | 3.5.16 | 4.2.1 | [CVE-2026-59414](https://spring.io/security/cve-2026-59414/) |
| spring-beans | 6.2.19 | 7.1.1 | [CVE-2026-59282](https://spring.io/security/cve-2026-59282/) |
| spring-web | 6.2.19 | 7.1.1 | [CVE-2026-47889](https://spring.io/security/cve-2026-47889/) |

공통 Spring API를 Boot 4 기준으로 컴파일한다. 기존 Boot 3 공개 타입이 구현하는
`HealthIndicator`는 Boot 3 Actuator API를 유지한다. Boot 3 Actuator 자동 설정 코드를
직접 참조하던 부분은 호스트 클래스와 환경 설정을 확인하는 조건으로 바꿨다.
Boot 3의 Actuator 자동 설정 모듈은 테스트에서만 사용한다. 개별 헬스 지표 속성의
우선순위, 빈 문자열, 잘못된 값, Actuator 자동 설정의 부재를 포함해 11개 테스트가 통과했다.

| 0.3.1 검사 | 구성 요소 수 | High 또는 Critical |
| --- | ---: | ---: |
| 전체 | 120 | 0 |
| Core | 14 | 0 |
| 공통 자동 설정 | 15 | 0 |
| Boot 3 Starter | 17 | 0 |
| Boot 4 Starter | 54 | 0 |

각 단독 런타임의 외부 패키지 이름과 버전은 공개본과 같았다. Java 17의 기본 빌드,
대체 프레임워크 빌드, 서명을 생략한 릴리스 프로필 빌드에서 네 JAR의 SHA-256이 일치했다.
검사한 소비자 앱이 같은 파일을 사용했는지도 대조했다. japicmp에서 네 모듈 모두
공개 API 변경이 없었고 Java 17과 21의 직접 참조 해석 검사 12회에서도 문제가 없었다.

## 앱에 남는 경고

Web MVC와 Actuator를 포함한 예제의 Maven 런타임을 [앱 검사 도구](../../consumer-tests/host-security/README.md)로 확인했다.
두 열에서 검출된 패키지, 버전, CVE, 심각도가 모두 일치했다.

| 앱 의존성 | Starter 제외 | Starter 추가 |
| --- | ---: | ---: |
| Boot 3.5.16, Framework 6.2.19, Tomcat 10.1.59 | 8 | 8 |
| Boot 3.5.16, Framework 6.2.19, Tomcat 10.1.63 | 7 | 7 |
| Boot 4.2.1, Framework 7.1.1, Tomcat 11.0.30 | 0 | 0 |

Boot 3 앱의 7건에는 위 4건과 `spring-webmvc`의 3건이 포함된다. 앱 단독 검사에서는
여전히 `BLOCK`으로 판정한다. CI 비교 검사는 Starter 때문에 새로 생긴 경고가 있는지,
앱의 주요 Spring 및 Tomcat 버전이 바뀌었는지, 검사한 모듈의 버전과 해시가 일치하는지 확인한다.
빌드에 사용하는 [검사 명령](../../RELEASING.md#review-the-five-dependency-scans)과 같은 순서로 로컬에서 실행했다.

부모 POM을 BOM으로 인용하는 경우도 별도로 확인했다. `langfuse-otel-java`만 가져와
위 네 Spring 패키지를 버전 없이 선언하면 0.3.0과 0.3.1 모두 4건이 검출됐다.
앱이 Boot 4.2.1 BOM을 먼저 가져오는 별도 실험에서는 네 패키지가 Boot 4.2.1과
Framework 7.1.1로 해석됐고 경고는 0건이었다. 이 실험은 앱의 Boot 4 이전 호환성을 보장하지 않는다.

Boot 3 호환성을 위해 부모 POM의 Spring 버전 관리를 유지했다. 관리 대상
`tomcat-embed-core`는 10.1.62에서 10.1.63으로 올렸다. 앱의 Spring 버전은 해당 앱의
패치된 Boot 부모 POM이나 BOM으로 관리해야 한다. 위 네 경고에 대한 Spring의 Boot 3.5.18과
Framework 6.2.20 패치는 Enterprise 지원 대상이다. 이 조합은 로컬에서 검증하지 못했다.

## 회귀 검사

각 행은 별도 실행 결과다. 모든 행에서 실패와 오류는 0건이었다.

| 범위 | 통과 | 건너뜀 |
| --- | ---: | ---: |
| Java 11 Core | 200 | 1 |
| Java 17 및 21 전체, Spring AI 1.0.9, LangChain4j 1.0.0 | 각각 604 | 각각 8 |
| Java 17 및 21 전체, Spring AI 1.1.8, LangChain4j 1.18.0 | 각각 607 | 각각 5 |
| Boot 3 설치 JAR과 호스트 의존성, Java 17 기본 조합 | 393 | 7 |
| Boot 3 설치 JAR과 호스트 의존성, Java 21 대체 조합 | 396 | 4 |
| Boot 3 및 4 소비자 행렬, Java 17 및 21 | 각각 49 | 0 |
| 기존 Core, Spring AI, LangChain4j 소비자 | 14 | 0 |
| 독립 SDK 예제 2개, Java 11, 17, 21 | 각각 8 | 0 |
| Core 운영 검사 | 10 | 1 |
| Core 사전 검사 | 23 | 2 |
| SBOM 정책 및 앱 비교 도구 | 28 | 0 |

실제 Langfuse에 연결하는 검사, 특정 LangChain4j 버전에서 사용할 수 없는 API 검사,
장시간 부하 검사가 건너뛴 항목에 해당한다. Java 17과 21의 Maven 모듈 테스트에서는
Mockito 에이전트를 미리 로드했다. 로컬 Tomcat에서 외부 no-op SDK로 Boot 3과 4를 각각
기동해 LangfuseOtel 빈 한 개와 `/actuator/health`의 HTTP 200 및 UP 응답을 확인했다.

SpotBugs, JaCoCo, Javadoc, 라이선스, 의존성 수렴 검사와 릴리스 버전 검사를 통과했다.
Docker 소켓에 접근할 수 없어 Langfuse 4.41.0과 4.97.0에서 실제 저장 후 조회는 수행하지 못했다.
공개 전에는 최종 커밋으로 원격 CI, 두 Docker 연동 검사와 장시간 부하 검사를 마쳐야 한다.
