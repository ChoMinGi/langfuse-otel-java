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

Open your Langfuse project, go to Tracing, and look for the newest trace from the
`spring-ai-ollama-example` service. One chat call produces one generation, named after the
Ollama model you selected, with token usage and no captured prompt or completion text.
