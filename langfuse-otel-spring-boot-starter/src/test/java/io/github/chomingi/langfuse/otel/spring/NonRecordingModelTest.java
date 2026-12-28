package io.github.chomingi.langfuse.otel.spring;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import io.github.chomingi.langfuse.otel.ContentCapturePolicy;
import io.github.chomingi.langfuse.otel.LangfuseOtel;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.image.ImageModel;
import org.springframework.ai.image.ImagePrompt;
import org.springframework.ai.image.ImageResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NonRecordingModelTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void droppedOrMetadataOnlySpansDoNotReadDocumentAndImageContent(boolean drop) {
        var provider = SdkTracerProvider.builder().setSampler(drop ? Sampler.alwaysOff() : Sampler.alwaysOn()).build();
        try (var sdk = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
             var client = LangfuseOtel.externalBuilder(sdk).contentCapturePolicy(
                     drop ? ContentCapturePolicy.captureAll() : ContentCapturePolicy.metadataOnly()).build()) {
            var doc = mock(Document.class);
            var model = mock(EmbeddingModel.class);
            var vector = new float[]{1f};
            when(model.embed(doc)).thenReturn(vector);
            assertThat(new TracingSpringAiEmbeddingModel(model, client).embed(doc)).isSameAs(vector);
            verify(doc, never()).getText();

            var segment = mock(TextSegment.class);
            var result = Response.from(List.of(dev.langchain4j.data.embedding.Embedding.from(vector)));
            var embeddings = mock(dev.langchain4j.model.embedding.EmbeddingModel.class);
            var inputs = List.of(segment);
            when(embeddings.embedAll(inputs)).thenReturn(result);
            var wrapped = new TracingLangChain4jEmbeddingModel(embeddings, client);
            assertThat(wrapped.embedAll(inputs)).isSameAs(result);
            verify(segment, never()).text();

            var image = mock(ImageModel.class);
            var prompt = mock(ImagePrompt.class);
            var response = mock(ImageResponse.class);
            when(image.call(prompt)).thenReturn(response);
            assertThat(new TracingSpringAiImageModel(image, client).call(prompt)).isSameAs(response);
            verify(prompt, never()).getInstructions();
            verify(response, never()).getResults();
        }
    }
}
