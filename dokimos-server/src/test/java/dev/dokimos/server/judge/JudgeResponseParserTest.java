package dev.dokimos.server.judge;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dokimos.server.judge.JudgeResponseParser.ParsedScore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JudgeResponseParserTest {

    @Test
    void parsesPlainJson() {
        ParsedScore result = JudgeResponseParser.parse("{\"score\": 0.8, \"reason\": \"good\"}", 0, 1);

        assertThat(result.parsed()).isTrue();
        assertThat(result.score()).isEqualTo(0.8);
        assertThat(result.reason()).isEqualTo("good");
    }

    @Test
    void parsesMarkdownWrappedJson() {
        ParsedScore result = JudgeResponseParser.parse("```json\n{\"score\": 1.0, \"reason\": \"perfect\"}\n```", 0, 1);

        assertThat(result.parsed()).isTrue();
        assertThat(result.score()).isEqualTo(1.0);
        assertThat(result.reason()).isEqualTo("perfect");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Here is my evaluation: {\"score\": 0.9, \"reason\": \"ok\"}",
                "Here is my evaluation:\n```json\n{\"score\": 0.9, \"reason\": \"ok\"}\n```\nLet me know.",
                "{\"score\": 0.9, \"reason\": \"ok\"}\nThe set {a, b} is covered.",
                "{\"score\": 0.9, \"reason\": \"ok\",}",
                "{'score': 0.9, 'reason': 'ok'}"
            })
    void readsTheScoreOfALooselyFormattedReply(String response) {
        ParsedScore result = JudgeResponseParser.parse(response, 0, 1);

        assertThat(result).isEqualTo(ParsedScore.of(0.9, "ok"));
    }

    @Test
    void failsOnALooselyFormattedReplyWithoutAValidScore() {
        assertThat(JudgeResponseParser.parse("My rating: {\"score\": 8}", 0, 1).parsed())
                .isFalse();
        assertThat(JudgeResponseParser.parse("My rating: {\"score\": \"0.9\"}", 0, 1)
                        .parsed())
                .isFalse();
        assertThat(JudgeResponseParser.parse("", 0, 1).parsed()).isFalse();
        assertThat(JudgeResponseParser.parse(null, 0, 1).parsed()).isFalse();
    }

    @Test
    void defaultsReasonWhenMissing() {
        ParsedScore result = JudgeResponseParser.parse("{\"score\": 0.5}", 0, 1);

        assertThat(result.parsed()).isTrue();
        assertThat(result.score()).isEqualTo(0.5);
        assertThat(result.reason()).isEqualTo("No reason provided.");
    }

    @Test
    void failsWhenScoreMissing() {
        ParsedScore result = JudgeResponseParser.parse("{\"reason\": \"no score here\"}", 0, 1);

        assertThat(result.parsed()).isFalse();
        assertThat(result.score()).isEqualTo(0.0);
        assertThat(result.reason()).contains("missing numeric score");
    }

    @Test
    void failsOnMalformedJson() {
        ParsedScore result = JudgeResponseParser.parse("not json at all", 0, 1);

        assertThat(result.parsed()).isFalse();
        assertThat(result.reason()).contains("Failed to parse judge response");
    }

    @Test
    void failsWhenScoreIsOutsideRange() {
        for (String score : new String[] {"8", "-0.1", "1e999"}) {
            ParsedScore result = JudgeResponseParser.parse("{\"score\": " + score + ", \"reason\": \"r\"}", 0, 1);

            assertThat(result.parsed()).isFalse();
            assertThat(result.score()).isEqualTo(0.0);
            assertThat(result.reason()).contains("must be between 0.0 and 1.0");
        }
    }

    @Test
    void acceptsScoresUpToTheLimitsOfACustomRange() {
        for (double score : new double[] {1, 3.5, 5}) {
            ParsedScore result = JudgeResponseParser.parse("{\"score\": " + score + "}", 1, 5);

            assertThat(result.parsed()).isTrue();
            assertThat(result.score()).isEqualTo(score);
        }
    }
}
