package com.zifang.z.agent.llm.infrastructure.llm.provider.openaicompatible;

import com.zifang.util.json.JsonCursor;
import com.zifang.util.json.JsonUtil;
import com.zifang.z.agent.llm.infrastructure.events.Message;
import com.zifang.z.agent.llm.infrastructure.events.ToolCallData;
import com.zifang.z.agent.llm.infrastructure.llm.provider.define.LlmStreamProvider;
import com.zifang.z.agent.llm.infrastructure.llm.provider.define.ToolDefinition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具环通道（{@code streamChat}）的单测：tool_calls 分片累积、用量帧、错误帧、请求体形态。
 *
 * <p>与 {@link OpenAiCompletionsStreamProviderParserTest} 的分工：那边锁正文/思考分通道，
 * 这边锁工具协议面。
 */
class OpenAiCompletionsStreamProviderToolCallTest {

    @Test
    @DisplayName("tool_calls 分片：同一 index 的 name/arguments 跨 chunk 累积成一次调用")
    void toolCallFragmentsAccumulate() {
        Recorder rec = new Recorder();
        OpenAiCompletionsStreamProvider provider = newProvider();
        OpenAiCompletionsStreamProvider.StreamState state = new OpenAiCompletionsStreamProvider.StreamState();

        provider.handleChunk("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]}}]}",
                rec.callbacks(), state);
        provider.handleChunk("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"function\":{\"arguments\":\"\\\"a.txt\\\"}\"}}]}}]}",
                rec.callbacks(), state);

        List<ToolCallData> calls = state.toToolCalls();
        assertEquals(1, calls.size(), "同一 index 的分片必须合并成一次调用");
        assertEquals("call_1", calls.get(0).getId());
        assertEquals("read_file", calls.get(0).getName());
        assertEquals("{\"path\":\"a.txt\"}", calls.get(0).getArguments());
    }

    @Test
    @DisplayName("多个 index 的工具调用按序累积")
    void multipleToolCallsKeepOrder() {
        OpenAiCompletionsStreamProvider provider = newProvider();
        OpenAiCompletionsStreamProvider.StreamState state = new OpenAiCompletionsStreamProvider.StreamState();

        provider.handleChunk("{\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":1,\"id\":\"c2\",\"function\":{\"name\":\"b\",\"arguments\":\"{}\"}},"
                + "{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"a\",\"arguments\":\"{}\"}}]}}]}",
                new Recorder().callbacks(), state);

        List<ToolCallData> calls = state.toToolCalls();
        assertEquals(2, calls.size());
        assertEquals("a", calls.get(0).getName(), "按 index 排序");
        assertEquals("b", calls.get(1).getName());
    }

    @Test
    @DisplayName("usage 帧（无 choices）也能被取到")
    void usageFrameIsParsed() {
        Recorder rec = new Recorder();
        OpenAiCompletionsStreamProvider provider = newProvider();
        OpenAiCompletionsStreamProvider.StreamState state = new OpenAiCompletionsStreamProvider.StreamState();

        provider.handleChunk("{\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7},\"choices\":[]}",
                rec.callbacks(), state);

        assertEquals(11L, rec.inputTokens);
        assertEquals(7L, rec.outputTokens);
    }

    @Test
    @DisplayName("网关错误帧 ⇒ onError（工具环通道）")
    void gatewayErrorFrameRaises() {
        Recorder rec = new Recorder();
        OpenAiCompletionsStreamProvider provider = newProvider();
        OpenAiCompletionsStreamProvider.StreamState state = new OpenAiCompletionsStreamProvider.StreamState();
        state.toolAware = true;

        provider.handleChunk("{\"error\":{\"message\":\"boom\",\"type\":\"invalid_request\"}}",
                rec.callbacks(), state);

        assertTrue(rec.error != null && rec.error.getMessage().contains("boom"),
                "错误帧必须变成 onError，实际=" + rec.error);
    }

    @Test
    @DisplayName("请求体：messages 数组保留 role/content/tool_calls/tool_call_id，tools 是 function 形态")
    void requestBodyCarriesMessagesAndTools() {
        OpenAiCompletionsStreamProvider provider = newProvider();

        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("你是助手"));
        messages.add(Message.user("读 a.txt"));
        messages.add(Message.assistantWithToolCalls("", List.of(
                new ToolCallData("c1", "read_file", "{\"path\":\"a.txt\"}"))));
        messages.add(Message.tool("内容", "c1"));

        Map<String, Object> schema = new LinkedHashMap<>();
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("path", new LinkedHashMap<>(Map.of("type", "string")));
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", List.of("path"));
        ToolDefinition def = new ToolDefinition("read_file", "读文件", schema);

        String body = provider.buildChatRequestBody(messages, List.of(def));
        JsonCursor root = JsonCursor.of(JsonUtil.parse(body));

        JsonCursor messageArray = root.path("messages");
        assertTrue(messageArray.isArray());
        assertEquals(4, messageArray.size());

        JsonCursor toolMsg = messageArray.at(3);
        assertEquals("tool", toolMsg.path("role").asText());
        assertEquals("c1", toolMsg.path("tool_call_id").asText(), "工具结果必须带 tool_call_id");

        JsonCursor assistant = messageArray.at(2);
        assertTrue(assistant.path("tool_calls").isArray(), "assistant 必须带 tool_calls");
        assertEquals("read_file", assistant.path("tool_calls").at(0).path("function").path("name").asText());

        JsonCursor tools = root.path("tools");
        assertTrue(tools.isArray());
        assertEquals("function", tools.at(0).path("type").asText());
        assertEquals("read_file", tools.at(0).path("function").path("name").asText());
        assertEquals("object", tools.at(0).path("function").path("parameters").path("type").asText());
        assertTrue(body.contains("\"include_usage\""), "工具环要向网关要 usage");
    }

    @Test
    @DisplayName("请求体：无工具时不带 tools 字段")
    void requestBodyWithoutTools() {
        OpenAiCompletionsStreamProvider provider = newProvider();
        String body = provider.buildChatRequestBody(List.of(Message.user("hi")), List.of());
        assertFalse(body.contains("\"tools\""), "没有工具就不该发 tools 字段");
    }

    // ── helpers ──

    private static OpenAiCompletionsStreamProvider newProvider() {
        return new OpenAiCompletionsStreamProvider("http://127.0.0.1:1", "test-key-not-a-secret", "test-model");
    }

    private static final class Recorder {
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder thought = new StringBuilder();
        private long inputTokens;
        private long outputTokens;
        private Throwable error;

        LlmStreamProvider.StreamCallbacks callbacks() {
            return new LlmStreamProvider.StreamCallbacks() {
                @Override
                public void onToken(String token) {
                    text.append(token);
                }

                @Override
                public void onThought(String th) {
                    thought.append(th);
                }

                @Override
                public void onComplete(String fullText) {
                }

                @Override
                public void onError(Throwable e) {
                    error = e;
                }

                @Override
                public void onUsage(long in, long out) {
                    inputTokens = in;
                    outputTokens = out;
                }
            };
        }
    }
}
