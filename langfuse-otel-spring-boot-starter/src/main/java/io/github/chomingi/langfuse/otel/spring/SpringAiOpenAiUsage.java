package io.github.chomingi.langfuse.otel.spring;

import org.springframework.ai.chat.metadata.Usage;

/** Optional provider bridge. The generic handler is usable without the OpenAI artifact. */
final class SpringAiOpenAiUsage {

    private static final String OPEN_AI_USAGE = "org.springframework.ai.openai.api.OpenAiApi$Usage";

    private SpringAiOpenAiUsage() {}

    static Encoded tryEncode(Usage usage) {
        Object nativeUsage = usage.getNativeUsage();
        if (nativeUsage == null || !OPEN_AI_USAGE.equals(nativeUsage.getClass().getName())) {
            return null;
        }
        try {
            return Codec.encode(nativeUsage, usage);
        } catch (LinkageError unsupportedProviderVersion) {
            // Application-owned providers outside the pinned matrix keep base usage.
            return null;
        }
    }

    record Encoded(String json, boolean inputPresent, boolean outputPresent, boolean totalPresent) {}

    private static boolean valid(Integer value) {
        return value != null && value >= 0;
    }

    private static final class Codec {

        private Codec() {}

        static Encoded encode(Object nativeUsage, Usage usage) {
            var reported = (org.springframework.ai.openai.api.OpenAiApi.Usage) nativeUsage;
            if (!matches(reported.promptTokens(), usage.getPromptTokens())
                    || !matches(reported.completionTokens(), usage.getCompletionTokens())
                    || !matches(reported.totalTokens(), usage.getTotalTokens())) {
                return null;
            }
            var prompt = reported.promptTokensDetails();
            var completion = reported.completionTokenDetails();
            return new Encoded(ModelUsageDetails.encode(reported.promptTokens(), reported.completionTokens(),
                    reported.totalTokens(), prompt == null ? null : prompt.cachedTokens(),
                    completion == null ? null : completion.reasoningTokens()),
                    valid(reported.promptTokens()), valid(reported.completionTokens()), valid(reported.totalTokens()));
        }

        private static boolean matches(Integer reported, Integer normalized) {
            return reported == null || reported.equals(normalized);
        }
    }
}
