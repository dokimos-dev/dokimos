package dev.dokimos.server.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

/** Older versions of the server stored JSON up to these limits, so it must stay readable. */
@SpringBootTest
@ActiveProfiles("test")
class JsonLimitsIntegrationTest {

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void readsAndWritesDeeplyNestedJson() {
        String json = "{\"a\":".repeat(900) + "1" + "}".repeat(900);

        assertThat(jsonMapper.writeValueAsString(jsonMapper.readValue(json, Map.class)))
                .isEqualTo(json);
    }

    @Test
    void keepsTheLimitForLongStrings() {
        assertThat(jsonMapper.tokenStreamFactory().streamReadConstraints().getMaxStringLength())
                .isEqualTo(20_000_000);
    }
}
