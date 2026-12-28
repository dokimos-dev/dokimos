package dev.dokimos.server.controller.v1;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.dokimos.server.controller.GlobalExceptionHandler;
import dev.dokimos.server.dto.v1.CreateTraceEvalRuleRequest;
import dev.dokimos.server.entity.TraceMatchType;
import dev.dokimos.server.service.TraceEvalRuleService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
class TraceEvalRuleControllerTest extends AbstractControllerTest {

    @Mock
    private TraceEvalRuleService ruleService;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new TraceEvalRuleController(ruleService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void createAndUpdate_shouldReturn400WhenThresholdIsOutsideTheRange() throws Exception {
        String rules = "/api/v1/projects/" + UUID.randomUUID() + "/trace-eval-rules";
        String rule = toJson(new CreateTraceEvalRuleRequest(
                "r", null, TraceMatchType.SPAN_NAME, null, "llm", UUID.randomUUID(), "j", "c", 1.0, 5.0, 0.5));

        for (var request : new MockHttpServletRequestBuilder[] {post(rules), put(rules + "/" + UUID.randomUUID())}) {
            mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(rule))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message")
                            .value(containsString("threshold must be between minScore and maxScore")));
        }
        verifyNoInteractions(ruleService);
    }
}
