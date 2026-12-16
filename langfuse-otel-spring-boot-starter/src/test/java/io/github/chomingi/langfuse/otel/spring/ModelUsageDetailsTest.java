package io.github.chomingi.langfuse.otel.spring;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.openai.api.OpenAiApi;

import static org.assertj.core.api.Assertions.assertThat;

class ModelUsageDetailsTest {

    @Test
    void ignoresAbsentAndNegativeCountsAndRetainsReportedZeros() {
        assertThat(ModelUsageDetails.encode(null, -1, null, 1, 0)).isNull();
        assertThat(ModelUsageDetails.encode(0, 0, 0, 0, 0))
                .isEqualTo("{\"input\":0,\"output\":0,\"total\":0,"
                        + "\"input_cached_tokens\":0,\"output_reasoning_tokens\":0}");
    }

    @Test
    void knownProviderCanReportNoCountsWithoutFallingBackToWrappedZeroes() {
        var raw = new OpenAiApi.Usage(null, null, null);
        var known = SpringAiOpenAiUsage.tryEncode(new DefaultUsage(null, null, null, raw));
        assertThat(known).isNotNull();
        assertThat(known.json()).isNull();
        assertThat(known.inputPresent()).isFalse();
        assertThat(known.outputPresent()).isFalse();
        assertThat(known.totalPresent()).isFalse();
    }

    @Test
    void invalidDetailsDoNotChangeEitherKnownAggregate() {
        assertThat(ModelUsageDetails.encode(3, 5, 8, 4, -1))
                .isEqualTo("{\"input\":3,\"output\":5,\"total\":8}");
        assertThat(ModelUsageDetails.encode(3, 5, 9, 1, 2))
                .isEqualTo("{\"input\":3,\"output\":5,\"total\":9}");
    }

    @Test
    void partialEnclosingCountsRemainPartialWithoutInventingTotal() {
        assertThat(ModelUsageDetails.encode(3, null, null, 2, 1))
                .isEqualTo("{\"input\":1,\"input_cached_tokens\":2}");
    }
}
