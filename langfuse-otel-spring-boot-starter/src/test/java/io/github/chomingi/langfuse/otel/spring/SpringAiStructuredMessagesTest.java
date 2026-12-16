package io.github.chomingi.langfuse.otel.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpringAiStructuredMessagesTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void projectsOrderedToolMessagesWithoutChangingProviderIds() throws Exception {
        var assistant = mock(AssistantMessage.class);
        when(assistant.getToolCalls()).thenReturn(List.of(
                new AssistantMessage.ToolCall("fixture_call", "function", "lookup_policy", "{\"sku\":\"x\"}")));
        var result = mock(ToolResponseMessage.class);
        when(result.getResponses()).thenReturn(List.of(
                new ToolResponseMessage.ToolResponse("fixture_call", "lookup_policy", "result")));
        String input = SpringAiStructuredMessages.input(List.of(new SystemMessage("rules"), new UserMessage("ask"),
                assistant, result), 4096);
        assertThat(SpringAiStructuredMessages.validInput(input)).isTrue();
        var rows = JSON.readTree(input);
        assertThat(rows).hasSize(4);
        assertThat(rows.get(0).path("role").asText()).isEqualTo("system");
        assertThat(rows.get(2).path("parts").get(0).path("id").asText()).isEqualTo("fixture_call");
        assertThat(rows.get(2).path("parts").get(0).path("arguments").asText()).isEqualTo("{\"sku\":\"x\"}");
        assertThat(rows.get(3).path("parts").get(0).path("id").asText()).isEqualTo("fixture_call");
    }

    @Test
    void preservesChoicePositionsAndDoesNotInventMissingFinishReason() throws Exception {
        String output = SpringAiStructuredMessages.output(List.of(new Generation(new AssistantMessage("one")),
                new Generation(new AssistantMessage("two"),
                        ChatGenerationMetadata.builder().finishReason("LENGTH").build())), 4096);
        assertThat(SpringAiStructuredMessages.validOutput(output)).isTrue();
        var rows = JSON.readTree(output);
        assertThat(rows.get(0).has("finish_reason")).isFalse();
        assertThat(rows.get(1).path("choice").asInt(-1)).isOne();
        assertThat(rows.get(1).path("finish_reason").asText()).isEqualTo("LENGTH");
        assertThat(SpringAiStructuredMessages.validOutput("[{\"role\":\"assistant\",\"parts\":[]}]")).isFalse();
        assertThat(SpringAiStructuredMessages.knownFinishReason("opaque-secret")).isFalse();
    }

    @Test
    void projectsMediaCategoriesWithoutUriBinaryOrFilename() throws Exception {
        var signed = new Media(MimeTypeUtils.IMAGE_PNG,
                URI.create("https://synthetic.invalid/private-object?signature=private-signature"));
        var binary = new Media(MimeTypeUtils.parseMimeType("application/pdf"),
                new ByteArrayResource("private-pdf".getBytes(StandardCharsets.UTF_8)));
        var input = SpringAiStructuredMessages.input(List.of(
                UserMessage.builder().text("fixture").media(signed, binary).build()), 4096);
        assertThat(SpringAiStructuredMessages.validInput(input)).isTrue();
        assertThat(input).doesNotContain("synthetic.invalid", "private-object", "private-signature", "private-pdf");
        var parts = JSON.readTree(input).get(0).path("parts");
        assertThat(parts.get(1).path("category").asText()).isEqualTo("image");
        assertThat(parts.get(2).path("category").asText()).isEqualTo("file");
    }

    @Test
    void rejectsBindingsThatExceedTheBudgetAndMalformedRedactedJson() {
        assertThat(SpringAiStructuredMessages.input(List.of(new UserMessage("\"".repeat(80))), 120)).isNull();
        assertThat(SpringAiStructuredMessages.validInput("[{\"role\":\"user\",\"parts\":[]}]true")).isFalse();
        assertThat(SpringAiStructuredMessages.validInput("[{\"role\":\"user\",\"parts\":[],\"role\":\"assistant\"}]"))
                .isFalse();
    }
}
