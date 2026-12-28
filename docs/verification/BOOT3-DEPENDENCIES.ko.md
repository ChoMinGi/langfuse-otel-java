# Boot 3 Starter 전이 의존성 검증

2026년 12월 26일 macOS arm64에서 통합 원본 `1e39b42`와 수정한 `0.3.0-SNAPSHOT`을 별도 Maven 저장소로 비교했다. Boot 3 Starter가 호스트에 Spring 버전을 전달하는 경로를 제거했다. **기존 호스트의 Spring 취약점은 남아 있으며 전체 배포 검사는 실패한다.**

## 무엇이 달라졌나

기존에는 Langfuse Starter만 선언해도 Boot 3.5.16과 Framework 6.2.19가 설치됐다. Boot와 Spring API를 선택 의존성으로 바꿨다. 애플리케이션이 기존 Boot Starter를 제공하고 Langfuse는 Core와 AspectJ를 가져온다. 별도의 AOP Starter가 없는 소비자에서 `@ObserveGeneration`의 실제 스팬 생성까지 확인했다.

이미 웹이나 배치 등 Boot Starter를 쓰는 앱은 기존 구성을 유지한다. Langfuse만으로 Boot를 설치하던 앱은 자체 Boot 부모 또는 BOM에 맞춰 `org.springframework.boot:spring-boot-starter`를 명시해야 한다.

## 전후 대조

같은 Trivy 0.72.0과 같은 DB(2026-12-25 19:14 UTC)를 사용했다. 테스트 의존성을 제외한 CycloneDX 1.6 SBOM을 비교했다. 표의 숫자는 Critical과 High의 합계로, 서로 다른 패키지에서 같은 CVE가 검출되면 각각 센다.

| 검사 범위 | 변경 전 | 변경 후 |
| --- | ---: | ---: |
| 부모나 BOM 없이 Langfuse Boot 3 Starter만 선언 | 2 | 0 |
| Boot 3.5.16 기본 Starter만 선언 | 2 | 2 |
| Boot 3.5.16 기본 Starter와 Langfuse Starter 함께 선언 | 2 | 2 |
| 선택 의존성을 포함한 라이브러리 전체 | 4 | 4 |

첫 행은 전이 의존성 검사이며 실행 가능한 Boot 앱의 안전성을 의미하지 않는다. 수정 후 두 번째와 세 번째 행의 Spring 모듈과 버전이 모두 일치했다. 호스트에는 `spring-boot-autoconfigure`와 `spring-beans`에서 각 1건이 남았다. 전체 검사에서는 `spring-boot-actuator-autoconfigure`와 `spring-web`도 검출됐다. 실제 서비스의 노출 조건은 별도 확인이 필요하다. [패키지별 검사 결과](0.3.0/boot3-dependencies.tsv)

## 검증

- 새 Maven Enforcer 검사는 원래 설치본에서 Spring 전이 의존성을 검출해 실패했고, 수정본에서 통과했다. Core와 AspectJ가 계속 제공되는지도 확인한다. CI와 릴리스 워크플로에 같은 검사를 추가했다.
- Java 11 Core 200개 통과, 1개 스킵. Java 17 전체 빌드 584개 통과, 8개 스킵. Java 21 전체 빌드 587개 통과, 5개 스킵. Java 17은 Spring AI 1.0.9와 LangChain4j 1.0.0, Java 21은 1.1.8과 1.18.0 조합이다.
- 기존 소비자 14개와 Boot 3 및 4 소비자 98개 통과. 예제 3개 패키징 성공. 로컬 테스트용 HTTP 서버를 사용했고 실제 Langfuse 저장 후 조회는 이번 범위에 포함하지 않았다.
- japicmp, SpotBugs, 라이선스와 커버리지 검사를 통과했다. HIGH/CRITICAL 차단 조건은 그대로 두고 실패를 확인했다. 원격 CI와 배포는 실행하지 않았다.

## 남은 조치

Spring이 안내한 해당 계열의 최소 수정판은 [Boot 3.5.18](https://spring.io/security/cve-2026-59414/)과 [Framework 6.2.20](https://spring.io/security/cve-2026-59282/)이다. [WebFlux 관련 공지](https://spring.io/security/cve-2026-47889/)도 같은 Framework 버전을 명시한다. 이 패치들은 Enterprise 지원 전용이다.

Boot 3 전용 `-Dspring-boot3.version` 옵션을 추가했다. 로컬에 3.5.18 BOM이 없어 유료 패치 조합 검증은 의존성 해석 단계에서 중단됐다. 같은 옵션을 전달해도 Boot 4 소비자 POM 검증은 통과했다. [패치 적용 빌드 절차](../../CONTRIBUTING.md#boot-3-dependency-check)에 따라 승인된 저장소에서 수정판을 확보한 뒤 라이브러리 전체와 실제 호스트를 각각 다시 검사해야 한다.
