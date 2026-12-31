# Java 첫 trace를 Langfuse에서 확인하기

[English](README.md)

이 예제는 Maven Central에 공개된 **langfuse-otel-core**로 고정된 질문과 답변을 Langfuse에 보내요.
모델은 호출하지 않아요. 실행할 때마다 observation 세 개가 만들어져요.

```text
java-first-trace       CHAIN
├── lookup-docs        TOOL
└── answer-question    GENERATION (model: demo-fixture)
```

처음 실행하는 분을 위한 짧은 안내예요. Windows PowerShell 명령, 애플리케이션에 적용하는 방법,
전체 문제 해결 표는 [영문 안내](README.md)에 있어요.

## 준비물

- JDK **11 이상**. `java -version`으로 확인할 수 있어요.
- Git과 Maven Central에 접속할 수 있는 인터넷 연결. Maven과 라이브러리는 Maven Wrapper(`./mvnw`)가 내려받으니
  Maven을 따로 설치하지 않아도 돼요.
- **Observations API v2**를 지원하는 Langfuse 프로젝트와 그 프로젝트의 키 쌍(public key, secret key).
  Langfuse Cloud는 이 API를 지원하고, 이 저장소의 self-hosted 검증은 Langfuse **4.41.0**으로 해요.

모델을 호출하지 않으니 OpenAI 같은 모델 제공자의 API 키는 필요 없어요.

## 실행하기

1. Langfuse 프로젝트를 만들거나 열고, **Settings → API Keys**에서 프로젝트 키 쌍을 만들어요.
2. 저장소를 내려받고 루트 디렉터리로 이동해요.

   ```bash
   git clone https://github.com/ChoMinGi/langfuse-otel-java.git
   cd langfuse-otel-java
   ```

3. 호스트와 키를 설정한 뒤 실행해요. 세 환경 변수는 Maven을 실행하는 같은 터미널에서 설정해야 해요.

   ```bash
   export LANGFUSE_HOST="https://cloud.langfuse.com"
   export LANGFUSE_PUBLIC_KEY="pk-lf-..."
   export LANGFUSE_SECRET_KEY="sk-lf-..."
   ./mvnw -B -ntp -f examples/first-trace/pom.xml compile exec:java
   ```

   Windows PowerShell에서는 [영문 안내의 실행 방법](README.md#run-it)에 있는 명령을 사용해 주세요.

### 리전별 호스트 선택

`LANGFUSE_HOST`에는 프로젝트를 만든 곳의 주소를 넣어요. 키는 그 프로젝트에서 만든 키여야 해요.

| 프로젝트 위치 | `LANGFUSE_HOST` |
| --- | --- |
| Cloud EU | `https://cloud.langfuse.com` |
| Cloud US | `https://us.cloud.langfuse.com` |
| Cloud Japan | `https://jp.cloud.langfuse.com` |
| Self-hosted | 직접 운영하는 서버의 HTTPS 주소. `/api` 같은 경로는 붙이지 않아요. |

## 결과 확인하기

의존성을 내려받고 나면 trace ID를 출력하고, Langfuse에 저장됐는지 최대 약 90초 동안 확인해요.
성공하면 다음과 같이 출력돼요.

```text
Sent synthetic trace: <trace-id>
Waiting up to 90 seconds for Langfuse ingestion...
Verified 3 observations: CHAIN -> TOOL + GENERATION
Verified parent links, synthetic input/output, and shared metadata.
Open: https://<your-host>/project/<your-project>/traces/<trace-id>
Read-back evidence: .../examples/first-trace/target/first-trace.json
```

- `Verified 3 observations: CHAIN -> TOOL + GENERATION`은 예제가 보낸 observation 세 개를 Langfuse API로
  다시 읽어서 찾았다는 뜻이에요. 부모인 `java-first-trace`(CHAIN) 아래에 도구 호출 `lookup-docs`(TOOL)와
  답변 생성 `answer-question`(GENERATION)이 있어요.
- 그다음 줄은 부모 연결, 입력과 출력, 공통 메타데이터까지 확인했다는 뜻이에요. 예제는 이 확인이 끝나야
  성공으로 종료해요. `flush()`가 성공한 것만으로는 Langfuse에 저장됐다고 보지 않아요.
- `Open:` 뒤의 주소를 같은 Langfuse 프로젝트에 로그인한 브라우저에서 열어 보세요. `java-first-trace` 아래에
  `lookup-docs`와 `answer-question`이 자식으로 표시돼요. 주소가 열리지 않으면 프로젝트의 trace 목록에서
  출력된 trace ID를 검색해 주세요.

![Langfuse에서 java-first-trace 아래에 연결된 lookup-docs와 answer-question](../../docs/images/first-trace.png)

모든 observation의 메타데이터에는 `synthetic-no-model-call`이 기록돼요. 모델을 호출하지 않았으니
토큰 수, 비용, 첫 토큰 시간은 비어 있어요.

## 막혔을 때

| 증상 | 확인할 것 |
| --- | --- |
| `Set LANGFUSE_...` | 세 환경 변수를 Maven을 실행하는 같은 터미널에서 설정했는지 확인해 주세요. |
| `LANGFUSE_HOST must be an HTTPS origin` | `https://`로 시작하고 `/api` 같은 경로가 없는 주소인지 확인해 주세요. |
| Java 또는 컴파일 오류 | `java -version`과 `./mvnw -version`이 JDK 11 이상을 사용하는지 확인해 주세요. |
| Read-back HTTP 401/403 | 프로젝트의 public/secret key를 사용했는지, 프로젝트와 같은 리전의 호스트를 넣었는지 확인해 주세요. |
| 90초 안에 observation을 모두 확인하지 못함 | 출력된 trace ID를 프로젝트에서 검색하고, 전송 오류와 Langfuse 서버 상태를 확인해 주세요. |

다른 증상은 [영문 문제 해결 표](README.md#troubleshooting)를 참고해 주세요.

## 어떻게 됐는지 알려 주세요

성공했든 막혔든 [설치 피드백 양식](https://github.com/ChoMinGi/langfuse-otel-java/issues/new?template=first_trace_feedback.yml)에
한국어로 남겨 주세요. Java와 OS 버전, 헷갈렸던 단계를 적어 주시면 도움이 돼요.
공개 이슈이니 API 키, 비공개 프롬프트, 고객 데이터, 개인 프로젝트 주소는 지우고 올려 주세요.
