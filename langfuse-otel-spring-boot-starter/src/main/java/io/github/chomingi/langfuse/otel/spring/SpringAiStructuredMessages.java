package io.github.chomingi.langfuse.otel.spring;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.content.MediaContent;

import java.io.IOException;
import java.io.Writer;
import java.util.List;
import java.util.Set;
import java.util.Locale;

/** Bounded projection of known message fields; never serializes a provider object or media payload. */
final class SpringAiStructuredMessages {
    private static final int ENTRY_LIMIT = 256;
    private static final int HARD_LIMIT = 65_536;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> FINISH_REASONS = Set.of("STOP", "LENGTH", "TOOL_CALLS", "FUNCTION_CALL",
            "TOOL_EXECUTION", "CONTENT_FILTER", "END_TURN", "MAX_TOKENS", "STOP_SEQUENCE", "TOOL_USE",
            "PAUSE_TURN", "REFUSAL", "SAFETY", "RECITATION", "OTHER");
    private static final Set<String> ROLES = Set.of("system", "user", "assistant", "tool");
    private static final Set<String> MEDIA = Set.of("image", "audio", "video", "file");

    private SpringAiStructuredMessages() {}

    static String input(List<Message> messages, int maximumLength) {
        if (messages == null || messages.isEmpty() || messages.size() > ENTRY_LIMIT) {
            return null;
        }
        return encode(maximumLength, (out, limit) -> {
            for (Message message : messages) {
                writeMessage(out, message, -1, null, limit);
            }
        });
    }

    static String output(List<Generation> choices, int maximumLength) {
        if (choices == null || choices.isEmpty() || choices.size() > ENTRY_LIMIT) {
            return null;
        }
        return encode(maximumLength, (out, limit) -> {
            int ordinal = 0;
            for (Generation choice : choices) {
                if (choice == null) {
                    throw new IOException("Unsupported generation");
                }
                writeMessage(out, choice.getOutput(), ordinal++, choice.getMetadata().getFinishReason(), limit);
            }
        });
    }

    static boolean validInput(String value) {
        return valid(value, false);
    }

    static boolean validOutput(String value) {
        return valid(value, true);
    }

    private static boolean valid(String value, boolean output) {
        if (value == null || value.length() > HARD_LIMIT) {
            return false;
        }
        try {
            JsonNode root = JSON.readTree(value);
            if (root == null || !root.isArray() || root.isEmpty()) {
                return false;
            }
            int ordinal = 0;
            for (JsonNode message : root) {
                JsonNode roleNode = message.path("role");
                String role = roleNode.asText("");
                if (!message.isObject() || !roleNode.isTextual() || !ROLES.contains(role)
                        || !message.path("parts").isArray() || message.has("choice") != output
                        || message.size() != 2 + (output ? 1 : 0) + (message.has("finish_reason") ? 1 : 0)) {
                    return false;
                }
                if (output && (!"assistant".equals(role) || !message.path("choice").isIntegralNumber()
                        || !message.path("choice").canConvertToInt() || message.path("choice").intValue() != ordinal++)) {
                    return false;
                }
                if (message.has("finish_reason") && (!output || !message.path("finish_reason").isTextual()
                        || !knownFinishReason(message.path("finish_reason").textValue()))) {
                    return false;
                }
                for (JsonNode part : message.path("parts")) {
                    if (!validPart(role, part)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private static boolean validPart(String role, JsonNode part) {
        if (!part.isObject() || !part.path("type").isTextual()) {
            return false;
        }
        return switch (part.path("type").textValue()) {
            case "text" -> !"tool".equals(role) && part.size() == 2 && part.path("text").isTextual();
            case "media" -> ("user".equals(role) || "assistant".equals(role)) && part.size() == 2
                    && part.path("category").isTextual() && MEDIA.contains(part.path("category").textValue());
            case "tool_call" -> "assistant".equals(role) && part.size() == 4 && part.path("id").isTextual()
                    && part.path("name").isTextual() && part.path("arguments").isTextual();
            case "tool_result" -> "tool".equals(role) && part.size() == 4 && part.path("id").isTextual()
                    && part.path("name").isTextual() && part.path("result").isTextual();
            default -> false;
        };
    }

    private static String encode(int maximumLength, WriteProjection projection) {
        int limit = Math.min(maximumLength, HARD_LIMIT);
        if (limit <= 0) {
            return null;
        }
        BoundedWriter buffer = new BoundedWriter(limit);
        try (JsonGenerator out = JSON.getFactory().createGenerator(buffer)) {
            out.writeStartArray();
            projection.write(out, limit);
            out.writeEndArray();
        } catch (IOException | RuntimeException failure) {
            return null;
        }
        return buffer.toString();
    }

    private static void writeMessage(JsonGenerator out, Message message, int ordinal, String reason, int limit)
            throws IOException {
        final String role;
        if (message instanceof SystemMessage) {
            role = "system";
        } else if (message instanceof UserMessage) {
            role = "user";
        } else if (message instanceof AssistantMessage) {
            role = "assistant";
        } else if (message instanceof ToolResponseMessage) {
            role = "tool";
        } else {
            throw new IOException("Unsupported message");
        }
        out.writeStartObject();
        out.writeStringField("role", role);
        if (ordinal >= 0) {
            out.writeNumberField("choice", ordinal);
            if (knownFinishReason(reason)) {
                out.writeStringField("finish_reason", reason);
            }
        }
        out.writeArrayFieldStart("parts");
        if (!(message instanceof ToolResponseMessage)) {
            String text = message.getText();
            if (text != null && !text.isEmpty()) {
                out.writeStartObject();
                out.writeStringField("type", "text");
                string(out, "text", text, limit);
                out.writeEndObject();
            }
        }

        if (message instanceof MediaContent content) {
            var media = content.getMedia();
            if (media != null) {
                if (media.size() > ENTRY_LIMIT) {
                    throw new IOException("Too many media parts");
                }
                for (var item : media) {
                    if (item == null || item.getMimeType() == null) {
                        continue;
                    }
                    String major = item.getMimeType().getType();
                    String category = switch (major) {
                        case "image", "audio", "video" -> major;
                        case "application" -> "file";
                        default -> null;
                    };
                    if (category != null) {
                        out.writeStartObject();
                        out.writeStringField("type", "media");
                        out.writeStringField("category", category);
                        out.writeEndObject();
                    }
                }
            }
        }

        if (message instanceof AssistantMessage assistant && assistant.getToolCalls() != null) {
            if (assistant.getToolCalls().size() > ENTRY_LIMIT) {
                throw new IOException("Too many tool calls");
            }
            for (var call : assistant.getToolCalls()) {
                if (call == null) {
                    throw new IOException("Unsupported tool call");
                }
                toolPart(out, "tool_call", call.id(), call.name(), "arguments", call.arguments(), limit);
            }
        } else if (message instanceof ToolResponseMessage tool && tool.getResponses() != null) {
            if (tool.getResponses().size() > ENTRY_LIMIT) {
                throw new IOException("Too many tool responses");
            }
            for (var response : tool.getResponses()) {
                if (response == null) {
                    throw new IOException("Unsupported tool response");
                }
                toolPart(out, "tool_result", response.id(), response.name(), "result", response.responseData(), limit);
            }
        }
        out.writeEndArray();
        out.writeEndObject();
    }

    private static void toolPart(JsonGenerator out, String type, String id, String name, String key, String value,
                                 int limit) throws IOException {
        if (!SpringAiToolObservability.isIdentifier(id) || !SpringAiToolObservability.isIdentifier(name)) {
            throw new IOException("Unsupported tool identifier");
        }
        out.writeStartObject();
        out.writeStringField("type", type);
        out.writeStringField("id", id);
        out.writeStringField("name", name);
        string(out, key, value, limit);
        out.writeEndObject();
    }

    private static void string(JsonGenerator out, String name, String value, int limit) throws IOException {
        if (value == null || value.length() > limit) {
            throw new IOException("Unsupported value or content exceeds budget");
        }
        out.writeStringField(name, value);
    }

    static boolean knownFinishReason(String reason) {
        return reason != null && reason.length() <= 24 && FINISH_REASONS.contains(reason.toUpperCase(Locale.ROOT));
    }

    @FunctionalInterface
    private interface WriteProjection {
        void write(JsonGenerator out, int limit) throws IOException;
    }

    private static final class BoundedWriter extends Writer {
        private final int limit;
        private final StringBuilder result;

        BoundedWriter(int limit) {
            this.limit = limit;
            this.result = new StringBuilder(Math.min(256, limit));
        }

        @Override
        public void write(char[] chars, int offset, int length) throws IOException {
            check(length);
            result.append(chars, offset, length);
        }

        @Override
        public void write(String value, int offset, int length) throws IOException {
            check(length);
            result.append(value, offset, offset + length);
        }

        @Override
        public void write(int value) throws IOException {
            check(1);
            result.append((char) value);
        }

        private void check(int length) throws IOException {
            if (length > limit - result.length()) {
                throw new IOException("Structured content exceeds budget");
            }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}

        @Override
        public String toString() {
            return result.toString();
        }
    }
}
