# Spring AI + Ollama example

One non-streaming chat call to a model running locally in [Ollama](https://ollama.com),
traced to Langfuse by the starter. The model runs on your machine; the trace still goes to
the Langfuse project you configure. Prompt and completion content capture is off by default.

Requires Java 17+, Ollama running locally, and a Langfuse project.

## Setup

Pull a model first, then pick it with `OLLAMA_MODEL` (any model you have installed works):

```bash
ollama pull llama3.2
export OLLAMA_MODEL="llama3.2"
# export OLLAMA_BASE_URL="http://localhost:11434"   # default

export LANGFUSE_PUBLIC_KEY="pk-lf-..."
export LANGFUSE_SECRET_KEY="sk-lf-..."
# export LANGFUSE_HOST="https://cloud.langfuse.com" # default; set for other regions or self-hosting
```

## Build and run

From the repository root, install the current development artifacts, then run the example:

```bash
./mvnw -B -ntp -DskipTests -Djacoco.skip=true install
./mvnw -f examples/spring-ai-ollama-example/pom.xml spring-boot:run
```

Pass your own question as arguments if you like:

```bash
./mvnw -f examples/spring-ai-ollama-example/pom.xml spring-boot:run \
  -Dspring-boot.run.arguments="Explain OpenTelemetry in one sentence."
```

## Finding the generation

In Langfuse, open Tracing and find the latest trace from `spring-ai-ollama-example`.
Look for one `ollama.chat` generation. Check the model and token usage in its details.
The prompt and completion text should be absent with the default settings.
