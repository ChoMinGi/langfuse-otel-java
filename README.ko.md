<img align="right" src="docs/images/trace-mark.png" alt="" width="72" height="72">

# langfuse-otel-java

Java 애플리케이션에서 한 요청이 어떤 도구와 모델을 거쳤는지 Langfuse에서 확인할 수 있어요.
OpenTelemetry로 호출을 연결하고, 모델이 제공하는 경우에는 토큰 사용량도 함께 기록해요.

[English](README.md) &nbsp; [한국어 가이드](https://chomingi.github.io/langfuse-otel-java/ko.html) &nbsp; [첫 실행 예제](examples/first-trace/README.ko.md) &nbsp; [질문하기](https://github.com/ChoMinGi/langfuse-otel-java/discussions/categories/q-a) &nbsp; [첫 기여 찾기](https://github.com/ChoMinGi/langfuse-otel-java/issues?q=is%3Aissue%20is%3Aopen%20label%3A%22good%20first%20issue%22)

## 어디서 시작하면 될까요?

| 사용 환경 | 시작하는 방법 |
| --- | --- |
| Spring Boot에서 Spring AI나 LangChain4j 사용 | [스타터를 추가](README.md#spring-boot-dedicated-exporter-quick-start)하면 지원하는 모델 빈의 호출이 자동으로 기록돼요. |
| 모델 API를 직접 호출하거나 비동기로 처리 | [Java 코어](docs/OBSERVATION-API.md)로 각 호출의 시작과 종료를 지정하고 부모 요청에 연결할 수 있어요. |
| 이미 OpenTelemetry SDK를 사용 중인 서비스 | [외부 SDK 설정](docs/spring-boot.md#choose-the-opentelemetry-sdk)으로 기존 SDK를 재사용할 수 있어요. SDK나 Collector에서 Langfuse로 전송하도록 설정해 주세요. |

코어는 Java 11 이상, 스타터는 Java 17 이상에서 사용할 수 있어요.
0.2.x는 운영 환경에서 사용해 볼 수 있는 프리뷰예요.
스타터를 적용하기 전에 [지원 버전](README.md#compatibility)과 [제약 사항](README.md#production-preview-limitations)을 확인해 주세요.

**0.2.4**부터 Spring AI가 기록한 스팬을 Langfuse에서 그대로 사용할 수 있어요. 도구 호출과 RAG 검색을 추적하고 모델별 토큰 사용량도 확인할 수 있어요. [Maven Central](https://central.sonatype.com/artifact/io.github.chomingi/langfuse-otel-core/0.2.4)에서 설치할 수 있고, 자세한 내용은 [변경 이력](CHANGELOG.md#024)에 있어요.

## 처음이라면

[첫 실행 예제](examples/first-trace/README.ko.md)는 Java 11 이상과 Langfuse 프로젝트 키로 실행할 수 있어요. 모델 API 키는 필요 없어요.
예제에서는 고정된 질문과 답변을 보내고, 도구 호출과 답변 생성이 하나의 요청 아래에 연결됐는지 확인해요.

![Langfuse에서 java-first-trace 아래에 연결된 lookup-docs와 answer-question](docs/images/first-trace.png)

예제는 미리 정해 둔 입력과 출력을 표시하도록 설정했어요.
실제 서비스에서는 Observation API와 자동 계측 모두 기본 설정에서 입력과 출력을 기록하지 않아요.
수집 범위를 바꾸려면 [본문 수집과 마스킹 설정](docs/spring-boot.md#input-output-and-exceptions)을 확인해 주세요.

## 함께 만들기

한국어로 편하게 [질문이나 아이디어](https://github.com/ChoMinGi/langfuse-otel-java/discussions)를 남겨 주세요.
설치가 잘 됐는지, 어디서 막혔는지만 [설치 피드백](https://github.com/ChoMinGi/langfuse-otel-java/issues/new?template=first_trace_feedback.yml)에 적어 주셔도 도움이 돼요.
공개 글에는 키나 실제 고객 데이터, 비공개 프롬프트를 포함하지 말아 주세요.

[로드맵](ROADMAP.md)에서 이미 반영된 변경, 다음 작업, 도움이 필요한 이슈을 확인할 수 있어요.
참여하기 전에 [행동강령](CODE_OF_CONDUCT.md)을 읽어 주세요.

직접 고쳐 보고 싶다면 [처음 참여하기 좋은 이슈](https://github.com/ChoMinGi/langfuse-otel-java/issues?q=is%3Aissue%20is%3Aopen%20label%3A%22good%20first%20issue%22)와
[기여 가이드](CONTRIBUTING.md)를 살펴보세요. 새 기능을 만들 계획이라면 먼저 이슈에서 이야기해 주세요.
