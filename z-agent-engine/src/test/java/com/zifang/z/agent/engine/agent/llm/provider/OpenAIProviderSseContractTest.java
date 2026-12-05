package com.zifang.z.agent.engine.agent.llm.provider;

import com.sun.net.httpserver.HttpServer;
import com.zifang.z.agent.engine.agent.llm.model.ChatCompletionsRequest;
import com.zifang.z.agent.engine.agent.llm.model.ChatMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAIProvider 流式 SSE 解析的契约测试（本地 HttpServer 喂真实 SSE 字节）。
 *
 * <p>为什么先有它再改实现：这四个 provider 此前**零测试覆盖**，而它们是已接线的生产流式链路。
 * 先把「该解析出什么」钉住，再把解析换成 z-util 的 SseParser，才能证明换得对。
 */
class OpenAIProviderSseContractTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String serve(String sseBody) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] body = sseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private List<LlmClient.StreamDelta> stream(String baseUrl) {
        OpenAIProvider provider = new OpenAIProvider(baseUrl, "test-key");
        List<LlmClient.StreamDelta> deltas = provider
                .streamChatFlux(new ChatCompletionsRequest("test-model", List.of(ChatMessage.user("hi"))))
                .collectList()
                .block(Duration.ofSeconds(15));
        assertNotNull(deltas, "流不应为 null");
        return deltas;
    }

    private static String contentOf(List<LlmClient.StreamDelta> deltas) {
        StringBuilder text = new StringBuilder();
        for (LlmClient.StreamDelta delta : deltas) {
            if (delta.getContent() != null) {
                text.append(delta.getContent());
            }
        }
        return text.toString();
    }

    /** 标准形态：注释行 + 两个正文帧 + 一个带 tool_calls 与 finish_reason 的帧 + [DONE]。 */
    @Test
    void parsesStandardFrames() throws Exception {
        String sse = ": keep-alive\n\n"
                + "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"delta\":{\"content\":\"世界\"}}]}\n\n"
                + "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"id\":\"call_1\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"q\\\":\\\"x\\\"}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";

        List<LlmClient.StreamDelta> deltas = stream(serve(sse));

        assertEquals("你好世界", contentOf(deltas));
        LlmClient.StreamDelta terminal = deltas.get(deltas.size() - 1);
        assertTrue(terminal.isDone(), "末帧应是 terminal");
        assertEquals("tool_calls", terminal.getFinishReason());
        assertNotNull(terminal.getToolCalls());
        assertEquals(1, terminal.getToolCalls().size());
        assertEquals("call_1", terminal.getToolCalls().get(0).getId());
        assertNotNull(terminal.getToolCalls().get(0).getFunction());
        assertEquals("search", terminal.getToolCalls().get(0).getFunction().getName());
        assertEquals("chatcmpl-1", deltas.get(0).getId());
    }

    /**
     * 冒号后没有空格的 {@code data:{...}} 形态：手写 {@code startsWith("data: ")} 会整帧丢掉，
     * 规范实现必须照收。
     */
    @Test
    void parsesFrameWithoutSpaceAfterColon() throws Exception {
        String sse = "data:{\"id\":\"chatcmpl-2\",\"choices\":[{\"delta\":{\"content\":\"无空格\"}}]}\n\n"
                + "data: [DONE]\n\n";

        List<LlmClient.StreamDelta> deltas = stream(serve(sse));

        assertEquals("无空格", contentOf(deltas));
    }

    /** 末帧没有以空行收尾（上游直接断流）：残帧必须补发，不能静默丢。 */
    @Test
    void emitsResidualFrameWithoutTrailingBlankLine() throws Exception {
        String sse = "data: {\"id\":\"chatcmpl-3\",\"choices\":[{\"delta\":{\"content\":\"残帧\"}}]}";

        List<LlmClient.StreamDelta> deltas = stream(serve(sse));

        assertEquals("残帧", contentOf(deltas));
    }

    /** 带 event:/id: 行的帧：正文仍要解析出来，且不能把元信息当成数据。 */
    @Test
    void toleratesEventAndIdLines() throws Exception {
        String sse = "event: message\n"
                + "id: 42\n"
                + "data: {\"id\":\"chatcmpl-4\",\"choices\":[{\"delta\":{\"content\":\"带元信息\"}}]}\n\n"
                + "data: [DONE]\n\n";

        List<LlmClient.StreamDelta> deltas = stream(serve(sse));

        assertEquals("带元信息", contentOf(deltas));
    }

    /** 空流（只有注释与 [DONE]）：不产出正文，且不能抛异常。 */
    @Test
    void emptyStreamYieldsNoContent() throws Exception {
        List<LlmClient.StreamDelta> deltas = stream(serve(": ping\n\ndata: [DONE]\n\n"));

        assertEquals("", contentOf(deltas));
        List<String> ids = new ArrayList<>();
        for (LlmClient.StreamDelta delta : deltas) {
            if (delta.getId() != null) {
                ids.add(delta.getId());
            }
        }
        assertTrue(ids.isEmpty(), "空流不应凭空造出 streamId");
    }
}
