package dev.dokimos.server.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.server.dto.v1.otlp.OtlpExportTraceServiceRequest;
import dev.dokimos.server.service.OtlpTraceParser.ParsedSpan;
import dev.dokimos.server.service.OtlpTraceParser.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit coverage for parsing the OTLP/HTTP JSON encoding into the server span model. */
class OtlpTraceParserTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OtlpTraceParser parser = new OtlpTraceParser();

    private OtlpExportTraceServiceRequest decode(String json) throws Exception {
        return objectMapper.readValue(json, OtlpExportTraceServiceRequest.class);
    }

    @Test
    void parsesSpanWithAttributesAndDerivedText() throws Exception {
        String json = """
                {
                  "resourceSpans": [{
                    "resource": {"attributes": [{"key": "service.name", "value": {"stringValue": "rag"}}]},
                    "scopeSpans": [{
                      "spans": [{
                        "traceId": "abc123",
                        "spanId": "span1",
                        "name": "llm.generate",
                        "startTimeUnixNano": "1700000000000000000",
                        "endTimeUnixNano": "1700000001000000000",
                        "status": {"code": "STATUS_CODE_OK"},
                        "attributes": [
                          {"key": "input", "value": {"stringValue": "what is 2+2"}},
                          {"key": "output", "value": {"stringValue": "4"}},
                          {"key": "tokens", "value": {"intValue": "12"}}
                        ]
                      }]
                    }]
                  }]
                }
                """;

        Result result = parser.parse(decode(json));

        assertThat(result.rejected()).isZero();
        assertThat(result.spans()).hasSize(1);
        ParsedSpan span = result.spans().get(0);
        assertThat(span.traceId()).isEqualTo("abc123");
        assertThat(span.name()).isEqualTo("llm.generate");
        assertThat(span.inputText()).isEqualTo("what is 2+2");
        assertThat(span.outputText()).isEqualTo("4");
        assertThat(span.statusCode()).isEqualTo("STATUS_CODE_OK");
        assertThat(span.startTimeUnixNano()).isEqualTo(1700000000000000000L);
        assertThat(span.attributes()).containsEntry("service.name", "rag").containsEntry("tokens", 12L);
    }

    @Test
    void skipsMalformedSpanNonFatally() throws Exception {
        String json = """
                {
                  "resourceSpans": [{
                    "scopeSpans": [{
                      "spans": [
                        {"spanId": "s", "name": "no-trace-id"},
                        {"traceId": "t1", "spanId": "s1", "name": "good"}
                      ]
                    }]
                  }]
                }
                """;

        Result result = parser.parse(decode(json));

        assertThat(result.rejected()).isEqualTo(1);
        assertThat(result.spans()).hasSize(1);
        assertThat(result.spans().get(0).name()).isEqualTo("good");
    }

    @Test
    void resolvesProjectNameFromResourceAttribute() throws Exception {
        String json = """
                {
                  "resourceSpans": [{
                    "resource": {"attributes": [{"key": "dokimos.project", "value": {"stringValue": "checkout"}}]},
                    "scopeSpans": [{
                      "spans": [{"traceId": "t1", "spanId": "s1", "name": "n"}]
                    }]
                  }]
                }
                """;

        Result result = parser.parse(decode(json));

        assertThat(result.spans().get(0).projectName()).isEqualTo("checkout");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"resourceSpans\": [null, {\"scopeSpans\": [{\"spans\": [{\"traceId\": \"abc123\", \"spanId\": \"span1\", \"name\": \"llm.generate\"}]}]}]}",
                "{\"resourceSpans\": [{\"scopeSpans\": [null, {\"spans\": [{\"traceId\": \"abc123\", \"spanId\": \"span1\", \"name\": \"llm.generate\"}]}]}]}"
            })
    void skipsNullResourceAndScopeSpanEntries(String json) throws Exception {
        Result result = parser.parse(decode(json));

        assertThat(result.spans()).hasSize(1);
        assertThat(result.rejected()).isZero();
    }

    @Test
    void emptyRequestYieldsNoSpans() throws Exception {
        Result result = parser.parse(decode("{}"));
        assertThat(result.spans()).isEmpty();
        assertThat(result.rejected()).isZero();
    }

    @Test
    void readsIdsInUpperAndLowerCaseAsTheSameId() throws Exception {
        String json = """
                {"resourceSpans": [{"scopeSpans": [{"spans": [
                  {"traceId": "5b8efff798038103d269b633813fc60c", "spanId": "eee19b7ec3c1b174", "name": "parent"},
                  {"traceId": "5B8EFFF798038103D269B633813FC60C", "spanId": "EEE19B7EC3C1B173",
                   "parentSpanId": "EEE19B7EC3C1B174", "name": "child"}
                ]}]}]}
                """;

        Result result = parser.parse(decode(json));

        ParsedSpan parent = result.spans().get(0);
        ParsedSpan child = result.spans().get(1);
        assertThat(parent.parentSpanId()).isNull();
        assertThat(child.traceId()).isEqualTo(parent.traceId());
        assertThat(child.spanId()).isEqualTo("eee19b7ec3c1b173");
        assertThat(child.parentSpanId()).isEqualTo(parent.spanId());
    }

    private ParsedSpan parseSpan(String attributes) throws Exception {
        Result result = parser.parse(decode("""
                {"resourceSpans": [{"scopeSpans": [{"spans": [
                  {"traceId": "t", "spanId": "s", "name": "chat", "attributes": [%s]}
                ]}]}]}""".formatted(attributes)));
        assertThat(result.rejected()).isZero();
        return result.spans().get(0);
    }

    @Test
    void readsGenAiMessagesThatAreAJsonString() throws Exception {
        ParsedSpan span = parseSpan("""
                {"key": "gen_ai.system_instructions", "value": {"stringValue":
                  "[{\\"type\\":\\"text\\",\\"content\\":\\"Be brief\\"}]"}},
                {"key": "gen_ai.input.messages", "value": {"stringValue":
                  "[{\\"role\\":\\"user\\",\\"parts\\":[{\\"type\\":\\"text\\",\\"content\\":\\"Capital of France?\\"}]}]"}},
                {"key": "gen_ai.output.messages", "value": {"stringValue":
                  "[{\\"role\\":\\"assistant\\",\\"parts\\":[{\\"type\\":\\"text\\",\\"content\\":\\"Paris\\"}]}]"}}""");

        assertThat(span.inputText()).isEqualTo("system: Be brief\n\nuser: Capital of France?");
        assertThat(span.outputText()).isEqualTo("Paris");
    }

    @Test
    void readsGenAiMessagesThatAreAList() throws Exception {
        ParsedSpan span = parseSpan("""
                {"key": "gen_ai.output.messages", "value": {"arrayValue": {"values": [{"kvlistValue": {"values": [
                  {"key": "role", "value": {"stringValue": "assistant"}},
                  {"key": "parts", "value": {"arrayValue": {"values": [{"kvlistValue": {"values": [
                    {"key": "type", "value": {"stringValue": "text"}},
                    {"key": "content", "value": {"stringValue": "Paris"}}]}}]}}}]}}]}}}""");

        assertThat(span.outputText()).isEqualTo("Paris");
        assertThat(span.attributes())
                .containsEntry(
                        "gen_ai.output.messages",
                        "[{\"role\":\"assistant\",\"parts\":[{\"type\":\"text\",\"content\":\"Paris\"}]}]");
    }

    @Test
    void otherKeysWinOverGenAiMessages() throws Exception {
        ParsedSpan span = parseSpan("""
                {"key": "output", "value": {"stringValue": "from output"}},
                {"key": "gen_ai.output.messages", "value": {"stringValue":
                  "[{\\"role\\":\\"assistant\\",\\"parts\\":[{\\"type\\":\\"text\\",\\"content\\":\\"Paris\\"}]}]"}}""");

        assertThat(span.outputText()).isEqualTo("from output");
    }

    @Test
    void otherListsAreStillIgnored() throws Exception {
        ParsedSpan span = parseSpan("""
                {"key": "output", "value": {"arrayValue": {"values": [{"stringValue": "a"}]}}},
                {"key": "gen_ai.output.messages", "value": {}}""");

        assertThat(span.outputText()).isNull();
        assertThat(span.attributes()).isEmpty();
    }

    /** These are not valid, but they were ignored before lists were read, and must not fail the request now. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{'arrayValue': []}",
                "{'arrayValue': 'x'}",
                "{'arrayValue': {'values': {}}}",
                "{'arrayValue': {'values': [1, 'a', null, {'intValue': {}}, {'boolValue': 'maybe'}]}}",
                "{'kvlistValue': []}",
                "{'kvlistValue': {'values': {'a': {'stringValue': 'b'}}}}",
                "{'kvlistValue': {'values': [1, {'key': 5}, {'key': 'a', 'value': 'b'}]}}"
            })
    void listsWithAnUnexpectedShapeDoNotFailTheRequest(String value) throws Exception {
        String json = value.replace('\'', '"');
        ParsedSpan span = parseSpan("""
                {"key": "some.list", "value": %s},
                {"key": "gen_ai.output.messages", "value": %s},
                {"key": "input", "value": {"stringValue": "still here"}}""".formatted(json, json));

        assertThat(span.inputText()).isEqualTo("still here");
        assertThat(span.outputText()).isNull();
        assertThat(span.attributes()).doesNotContainKey("some.list");
    }
}
