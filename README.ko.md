<img align="right" src="docs/images/trace-mark.png" alt="" width="72" height="72">

# langfuse-otel-java

**Spring Boot 3와 4에서 기존 APM을 유지하면서 Langfuse로 AI 호출을 추적할 수 있어요.**
APM에는 원래 스팬을 그대로 보내고 Langfuse에는 AI 호출과 연결에 필요한 부모 스팬을 같은 Trace ID로 보내요.
Spring을 사용하지 않는 Java 애플리케이션은 Core만 추가해도 돼요.

[English](README.md) &nbsp; [한국어 가이드](https://chomingi.github.io/langfuse-otel-java/ko.html) &nbsp; [첫 실행 예제](examples/first-trace/) &nbsp; [질문하기](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/q-a) &nbsp; [첫 기여 찾기](https://github.com/ChoMinGi/langfuse-otel-java/issues?q=is%3Aissue%20is%3Aopen%20label%3A%22good%20first%20issue%22)

## 어디서 시작하면 될까요?

| 사용 환경 | 시작하는 방법 |
| --- | --- |
| Spring Boot에서 기존 APM과 Langfuse를 함께 사용 | [Boot 버전에 맞는 스타터](README.md#spring-boot-with-an-existing-apm)를 추가하고 `additional` 모드를 선택하세요. |
| Langfuse 전용 SDK로 독립 샘플링 | [`standalone` 모드](README.md#spring-boot-dedicated-exporter-quick-start)를 사용하세요. |
| 모델 API를 직접 호출하거나 비동기로 처리 | [Java Core](docs/OBSERVATION-API.md)로 각 호출을 부모 요청에 연결할 수 있어요. |
| 이미 Collector가 Langfuse로 전송하는 서비스 | [`external` 모드](README.md#existing-opentelemetry-sdk)로 중복 전송을 피하세요. |

**0.3.1**에서 Core는 Java 11 이상, 두 스타터는 Java 17 이상을 지원해요.
기존 Boot 3 앱이라면 [업그레이드 가이드](docs/MIGRATION-0.3.md)에서 호스트 의존성과 WebFlux 요청 ID 전달 방식을 확인하세요.
Boot 3 스타터를 업데이트해도 앱에서 사용하는 Spring 버전은 그대로예요. 앱의 Spring Boot 부모 POM이나 BOM에 보안 패치를 적용하고 [실제 런타임 의존성](consumer-tests/host-security/README.md)을 확인하세요.
Boot 4 스타터는 Spring AI 2와 LangChain4j의 네이티브 관측을 사용해요.
[지원 버전](README.md#compatibility)과 [제약 사항](README.md#production-preview-limitations)도 확인해 주세요.

`additional`은 기존 APM의 샘플링 설정을 따라요. Langfuse로 보내는 데이터에서는 프롬프트와 응답 본문, 임의의 요청 속성을 제외해요.
모델 이름은 `langfuse.allowed-models`에 등록한 경우에만 보내요. [설정 예시](docs/spring-boot.md#boot-3-and-4-in-030)에서 필요한 의존성과 수집 범위를 확인할 수 있어요.

0.3.1의 Boot 3 데코레이터는 Spring AI `ChatModel`의 같은 스트림을 완료·오류·취소 처리 중에 다시 구독해도
원래 요청을 부모로 유지합니다. `ChatClient`로 새 요청을 만들 때는
[부모 컨텍스트를 직접 전달하세요](docs/spring-boot.md#resubscribing-to-spring-ai-streams).

## 처음이라면

[첫 실행 예제](examples/first-trace/)는 Java 11 이상과 Langfuse 프로젝트 키로 실행할 수 있어요. 모델 API 키는 필요 없어요.
이 예제와 [스레드 간 추적 예제](examples/cross-thread-trace/)는 Maven Central에 배포된 Core 0.3.0을 사용해요.
첫 실행 예제에서는 고정된 질문과 답변을 보내고, 도구 호출과 답변 생성이 하나의 요청 아래에 연결됐는지 확인해요.

![Langfuse에서 java-first-trace 아래에 연결된 lookup-docs와 answer-question](docs/images/first-trace.png)

예제는 미리 정해 둔 입력과 출력을 표시하도록 설정했어요.
실제 서비스에서는 Observation API와 자동 계측 모두 기본 설정에서 입력과 출력을 기록하지 않아요.
수집 범위를 바꾸려면 [본문 수집과 마스킹 설정](docs/spring-boot.md#input-output-and-exceptions)을 확인해 주세요.

## 함께 만들기

한국어로 편하게 [질문이나 아이디어](https://github.com/ChoMinGi/langfuse-otel-java/discussions)를 남겨 주세요.
설치가 잘 됐는지, 어디서 막혔는지만 [설치 피드백](https://github.com/ChoMinGi/langfuse-otel-java/issues/new?template=first_trace_feedback.yml)에 적어 주셔도 도움이 돼요.
공개 글에는 키나 실제 고객 데이터, 비공개 프롬프트를 포함하지 말아 주세요.

[로드맵](ROADMAP.md)에서 이미 반영된 변경, 다음 작업, 도움이 필요한 이슈를 확인할 수 있어요.
참여하기 전에 [행동강령](CODE_OF_CONDUCT.md)을 읽어 주세요.

직접 고쳐 보고 싶다면 [처음 참여하기 좋은 이슈](https://github.com/ChoMinGi/langfuse-otel-java/issues?q=is%3Aissue%20is%3Aopen%20label%3A%22good%20first%20issue%22)와
[기여 가이드](CONTRIBUTING.md)를 살펴보세요. 새 기능을 만들 계획이라면 먼저 이슈에서 이야기해 주세요.
