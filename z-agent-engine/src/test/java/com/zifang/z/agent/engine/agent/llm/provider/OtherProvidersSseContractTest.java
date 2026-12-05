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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * MiniMax / Spark / Ollama 三个 provider 的 SSE 契约测试。
 *
 * <p>与 {@link OpenAIProviderSseContractTest} 同款口径：本地 HttpServer 喂真实 SSE 字节，
 * 既钉住「标准帧必须解析出来」（防转换改坏），也钉住「{@code data:{...}} 无空格帧必须解析出来」
 * （旧手写实现会整帧丢掉）。
 */
class OtherProvidersSseContractTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String serve(String path, String body) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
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

    private static ChatCompletionsRequest request() {
        return new ChatCompletionsRequest("test-model", List.of(ChatMessage.user("hi")));
    }

    private static String openAiStyleFrames(String... contents) {
        StringBuilder sse = new StringBuilder();
        for (String content : contents) {
            sse.append("data: {\"id\":\"x\",\"choices\":[{\"delta\":{\"content\":\"")
                    .append(content).append("\"}}]}\n\n");
        }
        return sse.append("data: [DONE]\n\n").toString();
    }

    private static String noSpaceFrame(String content) {
        return "data:{\"id\":\"x\",\"choices\":[{\"delta\":{\"content\":\"" + content + "\"}}]}\n\n"
                + "data: [DONE]\n\n";
    }

    @Test
    void minimaxParsesStandardFrames() throws Exception {
        String base = serve("/chat/completions", openAiStyleFrames("你好", "世界"));
        List<LlmClient.StreamDelta> deltas = new MiniMaxProvider(base, "k")
                .streamChatFlux(request()).collectList().block(Duration.ofSeconds(15));

        assertNotNull(deltas);
        assertEquals("你好世界", contentOf(deltas));
    }

    @Test
    void minimaxParsesFrameWithoutSpaceAfterColon() throws Exception {
        String base = serve("/chat/completions", noSpaceFrame("无空格"));
        List<LlmClient.StreamDelta> deltas = new MiniMaxProvider(base, "k")
                .streamChatFlux(request()).collectList().block(Duration.ofSeconds(15));

        assertNotNull(deltas);
        assertEquals("无空格", contentOf(deltas));
    }

    @Test
    void sparkParsesStandardFrames() throws Exception {
        String base = serve("/chat/completions", openAiStyleFrames("星火", "回答"));
        List<LlmClient.StreamDelta> deltas = new SparkProvider(base, "k")
                .streamChatFlux(request()).collectList().block(Duration.ofSeconds(15));

        assertNotNull(deltas);
        // SparkProvider 的既有语义：逐帧发增量块，流结束后再发一个「全量内容」块
        // （SparkProvider.java 里 contentBuf.length() > 0 那段），所以拼接结果是两遍。
        // 这里按既有行为断言 —— 目的是证明换解析器没有改坏它。
        assertEquals("星火回答星火回答", contentOf(deltas));
    }

    @Test
    void sparkParsesFrameWithoutSpaceAfterColon() throws Exception {
        String base = serve("/chat/completions", noSpaceFrame("无空格"));
        List<LlmClient.StreamDelta> deltas = new SparkProvider(base, "k")
                .streamChatFlux(request()).collectList().block(Duration.ofSeconds(15));

        assertNotNull(deltas);
        // 同上：增量块 + 流尾全量块
        assertEquals("无空格无空格", contentOf(deltas));
    }

    @Test
    void ollamaParsesStandardFrames() throws Exception {
        String sse = "data: {\"message\":{\"content\":\"本地\"}}\n\n"
                + "data: {\"message\":{\"content\":\"模型\"}}\n\n"
                + "data: [DONE]\n\n";
        String base = serve("/api/chat", sse);
        List<LlmClient.StreamDelta> deltas = new OllamaProvider(base)
                .streamChatFlux(request()).collectList().block(Duration.ofSeconds(15));

        assertNotNull(deltas);
        assertEquals("本地模型", contentOf(deltas));
    }

    @Test
    void ollamaParsesFrameWithoutSpaceAfterColon() throws Exception {
        String sse = "data:{\"message\":{\"content\":\"无空格\"}}\n\ndata: [DONE]\n\n";
        String base = serve("/api/chat", sse);
        List<LlmClient.StreamDelta> deltas = new OllamaProvider(base)
                .streamChatFlux(request()).collectList().block(Duration.ofSeconds(15));

        assertNotNull(deltas);
        assertEquals("无空格", contentOf(deltas));
    }
}
