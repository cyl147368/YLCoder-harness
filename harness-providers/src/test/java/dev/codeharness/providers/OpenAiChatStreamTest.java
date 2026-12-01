package dev.codeharness.providers;

import dev.codeharness.core.model.FinishReason;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class OpenAiChatStreamTest {
    private static OpenAiChatStream protectedParser() {
        return new OpenAiChatStream(null, new ProviderErrors(ProviderConfig.of("openai", "mock", "secret")));
    }
    @Test void explicitRequestErrorsDoNotSuggestAnImmediateFallback() {
        for (String code : List.of("invalid_api_key", "insufficient_quota", "rate_limit_exceeded", "invalid_request_error", "401", "403", "429")) {
            for (String field : List.of("type", "code", "status", "status_code")) {
                String event = "{\"error\":{\"" + field + "\":\"" + code + "\",\"message\":\"secret\"}}";
                var failure = assertThrows(ProviderException.class, () -> protectedParser().onEvent(event));
                assertFalse(failure.streamFallbackSuggested(), code);
                assertFalse(failure.getMessage().contains("secret"));
            }
        }
    }
    @Test void upstreamErrorAndWrongProtocolAreDistinctFromMalformedChunksAndNeverLeakPayload() {
        for (String event : List.of("{\"error\":{\"message\":\"secret\"}}", "{\"type\":\"response.created\",\"response\":{\"private\":\"secret\"}}")) {
            var parser = protectedParser();
            var failure = assertThrows(ProviderException.class, () -> parser.onEvent(event));
            assertTrue(failure.streamFallbackSuggested());
            assertFalse(failure.getMessage().contains("secret"));
            assertFalse(failure.getMessage().contains("分块结构无效"));
            assertThrows(ProviderException.class, parser::response);
        }
        assertFalse(assertThrows(ProviderException.class, () -> protectedParser().onEvent("{}")).streamFallbackSuggested());
    }
    @Test void emitsVisibleTextAndReassemblesParallelArgumentsOnlyAfterDone() {
        var deltas = new ArrayList<String>();
        var parser = new OpenAiChatStream(deltas::add);
        parser.onEvent(chunk("{\"role\":\"assistant\",\"content\":\"Read \"}", null));
        parser.onEvent(chunk("""
                {"content":"files","tool_calls":[
                  {"index":1,"type":"function","id":"call_b","function":{"name":"read_file","arguments":"{"}},
                  {"index":0,"type":"function","id":"call_a","function":{"name":"read_file","arguments":"{"}}]}
                """, null));
        parser.onEvent(chunk("""
                {"tool_calls":[
                  {"index":0,"function":{"arguments":"\\\"path\\\":\\\"a\\\"}"}},
                  {"index":1,"function":{"arguments":"\\\"path\\\":\\\"b\\\"}"}}]}
                """, "tool_calls"));
        assertThrows(ProviderException.class, parser::response);
        parser.onEvent("{\"choices\":[],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":4,\"prompt_tokens_details\":{\"cached_tokens\":8}}}");
        assertFalse(parser.onEvent("[DONE]"));
        var response = parser.response();
        assertEquals(List.of("Read ", "files"), deltas);
        assertEquals("Read files", response.text());
        assertEquals(FinishReason.TOOL_CALLS, response.finishReason());
        assertEquals(List.of("call_a", "call_b"), response.toolCalls().stream().map(call -> call.id()).toList());
        assertEquals("{\"path\":\"b\"}", response.toolCalls().get(1).argumentsJson());
        assertEquals(20, response.usage().inputTokens());
        assertEquals(8, response.usage().cachedInputTokens());
    }

    @Test void failedCompletionNeverExposesPartialCalls() {
        for (String reason : List.of("length", "content_filter")) {
            var parser = protectedParser();
            parser.onEvent(chunk("{\"tool_calls\":[{\"index\":0,\"type\":\"function\",\"id\":\"call_a\",\"function\":{\"name\":\"write_file\",\"arguments\":\"{\"}}]}", reason));
            parser.onEvent("[DONE]");
            assertTrue(parser.response().toolCalls().isEmpty());
            assertEquals(reason.equals("length") ? FinishReason.LENGTH : FinishReason.CONTENT_FILTER, parser.response().finishReason());
        }
    }

    @Test void truncatedStreamKeepsOnlyCallSummariesAndPreservesUsageMetadata() {
        var parser = protectedParser();
        String partial = "{\"path\":\"src/Report.java\",\"content\":\"未完成";
        var delta = AbstractHttpChatModel.JSON.createObjectNode();
        delta.putArray("tool_calls").addObject().put("index", 0).put("type", "function").put("id", "call_a")
                .putObject("function").put("name", "write_file").put("arguments", partial);
        parser.onEvent(chunk(delta.toString(), "length"));
        parser.onEvent("{\"choices\":[],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":3000,\"prompt_tokens_details\":{\"cached_tokens\":8}}}");
        parser.onEvent("[DONE]");
        var response = parser.response();
        assertEquals(FinishReason.LENGTH, response.finishReason());
        assertTrue(response.toolCalls().isEmpty(), "残缺调用不可暴露为可执行工具调用");
        var metadata = response.providerMetadata();
        assertEquals("1", metadata.get("truncation.count"));
        assertEquals("write_file", metadata.get("truncation.0.name"));
        assertEquals("src/Report.java", metadata.get("truncation.0.path"));
        assertEquals(String.valueOf(partial.length()), metadata.get("truncation.0.argumentChars"));
        var expectedUsage = UsageReporting.metadata(true, true, true);
        expectedUsage.forEach((key, value) -> assertEquals(value, metadata.get(key), key));
        assertEquals(20, response.usage().inputTokens());
        assertEquals(3000, response.usage().outputTokens());
        assertEquals(8, response.usage().cachedInputTokens());
        assertFalse(metadata.values().stream().anyMatch(value -> value.contains("未完成")), "摘要不得携带参数正文");
    }

    @Test void rejectsMalformedFragmentAndEnvelopeWithoutLeakingPayload() {
        for (String event : List.of("{}", "{\"choices\":[],\"error\":{\"message\":\"secret\"}}", "{\"choices\":[],\"choices\":[]}",
                chunk("{\"content\":42}", null), chunk("{\"function_call\":{}}", null),
                chunk("{\"tool_calls\":[{\"index\":128}]}", null), chunk("{\"tool_calls\":[{\"index\":-1}]}", null),
                chunk("{\"tool_calls\":[{\"index\":0},{\"index\":0}]}", null),
                chunk("{\"tool_calls\":[{\"index\":0,\"type\":\"computer\"}]}", null),
                chunk("{}", "secret"), "{\"choices\":[],\"usage\":{\"prompt_tokens\":-1}}", "{\"choices\":[]} {}")) {
            var failure = assertThrows(ProviderException.class, () -> protectedParser().onEvent(event));
            assertFalse(failure.getMessage().contains("secret"));
            assertNull(failure.getCause());
        }
    }

    @Test void rejectsMissingCompletionAndStrictlyValidatesFinalCalls() {
        var unfinished = protectedParser();
        assertThrows(ProviderException.class, () -> unfinished.onEvent("[DONE]"));
        for (String args : List.of("[]", "{\"x\":1,\"x\":2}", "{} {}")) {
            var parser = protectedParser();
            var delta = AbstractHttpChatModel.JSON.createObjectNode();
            delta.putArray("tool_calls").addObject().put("index", 0).put("type", "function").put("id", "call_a")
                    .putObject("function").put("name", "read").put("arguments", args);
            parser.onEvent(chunk(delta.toString(), "tool_calls"));
            parser.onEvent("[DONE]");
            assertThrows(ProviderException.class, parser::response);
        }
    }

    @Test void observerFailureIsIsolatedAndTextIsBounded() {
        var parser = new OpenAiChatStream(delta -> { throw new IllegalStateException("observer secret"); });
        parser.onEvent(chunk("{\"content\":\"done\"}", "stop"));
        parser.onEvent("[DONE]");
        assertEquals("done", parser.response().text());
        var oversized = protectedParser();
        assertThrows(ProviderException.class, () -> oversized.onEvent(chunk("{\"content\":\"" + "x".repeat(1_048_577) + "\"}", null)));
    }

    @Test void lengthStagesDistinguishMissingNameArgumentsAndRepeatedFragments() {
        // 顺序为：片段、调用、具名调用、带非空参数调用、参数字符、正文字符、摘要。
        assertStages(List.of("{}"), List.of(0,0,0,0,0,0,0,0));
        assertStages(List.of("{\"reasoning_content\":\"abcd\"}"), List.of(0,0,0,0,0,0,4,0));
        assertStages(List.of("{\"content\":\"计划\"}"), List.of(0,0,0,0,0,2,0,0));
        assertStages(List.of("{\"tool_calls\":[{\"index\":0,\"id\":\"c\"}]}"), List.of(1,1,0,0,0,0,0,0));
        assertStages(List.of("{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"write_file\",\"arguments\":\"\"}}]}"), List.of(1,1,1,0,0,0,0,1));
        assertStages(List.of("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"abc\"}}]}"), List.of(1,1,0,1,3,0,0,0));
        assertStages(List.of(
                "{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"write_file\",\"arguments\":\"a\"}},{\"index\":1,\"function\":{\"arguments\":\"b\"}}]}",
                "{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"cd\"}}]}"), List.of(3,2,1,2,4,0,0,1));
    }

    private static void assertStages(List<String> deltas, List<Integer> expected) {
        var parser = protectedParser();
        for (String delta : deltas) parser.onEvent(chunk(delta, null));
        parser.onEvent(chunk("{}", "length")); parser.onEvent("[DONE]");
        var response = parser.response();
        assertTrue(response.toolCalls().isEmpty(), "阶段诊断不可变成可执行调用");
        var keys = List.of("fragments", "calls", "namedCalls", "argumentCalls", "argumentChars", "textChars", "reasoningChars", "summaryCalls");
        for (int i = 0; i < keys.size(); i++) assertEquals(expected.get(i).toString(), response.providerMetadata().get("truncation.stage." + keys.get(i)), keys.get(i));
        assertEquals(expected.getLast().toString(), response.providerMetadata().get("truncation.count"));
    }

    @Test void normalAndFilteredRepliesDoNotExposeLengthStages() {
        for (String reason : List.of("stop", "content_filter")) {
            var parser = protectedParser(); parser.onEvent(chunk("{}", reason)); parser.onEvent("[DONE]");
            assertTrue(parser.response().providerMetadata().keySet().stream().noneMatch(key -> key.startsWith("truncation.")));
        }
    }

    private static String chunk(String delta, String finish) {
        return "{\"choices\":[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":"
                + (finish == null ? "null" : "\"" + finish + "\"") + "}]}";
    }
}
