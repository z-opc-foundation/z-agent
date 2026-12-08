package com.zifang.z.agent.llm.infrastructure.llm.provider.openaicompatible;

import com.zifang.util.json.JsonCursor;
import com.zifang.util.json.JsonUtil;
import com.zifang.util.json.model.JsonArray;
import com.zifang.util.json.model.JsonObject;
import com.zifang.z.agent.llm.infrastructure.events.Message;
import com.zifang.z.agent.llm.infrastructure.events.ToolCallData;
import com.zifang.z.agent.llm.infrastructure.llm.provider.define.LlmStreamProvider;
import com.zifang.z.agent.llm.infrastructure.llm.provider.define.ToolDefinition;
import okhttp3.*;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * OpenAI-compatible LLM stream provider — 真发 SSE 流式请求到 minimaxi.com / hermes 等 OpenAI 兼容网关。
 *
 * <p>协议：OpenAI Chat Completions streaming（POST {baseUrl}/chat/completions, Authorization: Bearer xxx, stream=true）。
 * 响应格式：{@code data: {json}\n\n} 增量块，{@code [DONE]} 表示结束。
 *
 * <p><b>两条对外通道</b>：
 * <ul>
 *   <li>{@link #stream(String, String, StreamCallbacks)}——旧协议：{@code prompt + systemPrompt}
 *       （消息被压成一段文本）；</li>
 *   <li>{@link #streamChat(List, List, StreamCallbacks)}——工具环协议：完整 {@code messages} 数组 + {@code tools}
 *       （模型可回 {@code delta.tool_calls}）。</li>
 * </ul>
 *
 * <p>stream() / streamChat() 均同步阻塞直到 LLM 流结束（onClosed / onFailure / readTimeout）：
 * <ul>
 *   <li>逐 token 通过 callbacks.onToken 推回（<b>只含正文</b>）</li>
 *   <li>逐段思考通过 callbacks.onThought 推回（<b>独立通道</b>，2026-10-25 起不再混进正文流）</li>
 *   <li>工具调用整轮结束时通过 callbacks.onToolCalls 推回（工具名与入参要攒齐才知道）</li>
 *   <li>token 用量通过 callbacks.onUsage 推回</li>
 *   <li>正常结束通过 callbacks.onComplete(fullText) 报告（fullText 只含正文）</li>
 *   <li>中途错误通过 callbacks.onError 报告，并解除阻塞</li>
 * </ul>
 *
 * <p><b>正文 / 思考分通道的由来</b>：老协议把思考以无闭合的 {@code "[REASONING:]"} 前缀塞进正文流，
 * 而上游 content / reasoning_content <b>交替</b>下发 ⇒ 思考块会插进 JSON 的键名/值中间
 * （实测：{@code {"dispa[REASONING:]。tches":[…]}}）⇒ 标记不携带边界、事后无法还原
 * ⇒ 下游 JSON 解析必失败 ⇒ 群聊派单零回复。
 * 现在思考走 {@link StreamCallbacks#onThought(String)}，正文流恒为纯正文。
 */
public class OpenAiCompletionsStreamProvider implements LlmStreamProvider {

    private static final Logger log = LogManager.getLogger(OpenAiCompletionsStreamProvider.class);

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    /**
     * 单次读空闲上限：30 秒（网关长时间不出增量时兜底）。
     */
    private static final int DEFAULT_READ_TIMEOUT_SECONDS = 30;

    /**
     * 单次 stream() 阻塞上限：60 秒（防止 onFailure 不触发时永久卡死）。
     */
    private static final int DEFAULT_AWAIT_SECONDS = 60;

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final OkHttpClient httpClient;
    private final int awaitSeconds;
    /** 采样温度（工具环场景常用较低温度） */
    private volatile double temperature = 0.7;
    /** 取消标记：流式过程中命中即中断本轮（用户点停止） */
    private volatile BooleanSupplier cancelCheck;
    /** 当前 SSE 连接（供 {@link #stop()} 主动断开） */
    private volatile EventSource currentEventSource;

    public OpenAiCompletionsStreamProvider(String baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, DEFAULT_READ_TIMEOUT_SECONDS, DEFAULT_AWAIT_SECONDS);
    }

    /**
     * @param readTimeoutSeconds 单次读空闲上限（秒）；<=0 走默认
     * @param awaitSeconds       单轮流阻塞上限（秒）；<=0 走默认
     */
    public OpenAiCompletionsStreamProvider(String baseUrl, String apiKey, String model,
                                           int readTimeoutSeconds, int awaitSeconds) {
        this(baseUrl, apiKey, model, readTimeoutSeconds, awaitSeconds, null);
    }

    /**
     * @param cancelCheck 流式过程中的取消标记（命中即中断本轮并回调 {@code onCancelled}）；可为 null
     */
    public OpenAiCompletionsStreamProvider(String baseUrl, String apiKey, String model,
                                           int readTimeoutSeconds, int awaitSeconds,
                                           BooleanSupplier cancelCheck) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.awaitSeconds = awaitSeconds > 0 ? awaitSeconds : DEFAULT_AWAIT_SECONDS;
        this.cancelCheck = cancelCheck;
        int readTimeout = readTimeoutSeconds > 0 ? readTimeoutSeconds : DEFAULT_READ_TIMEOUT_SECONDS;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(readTimeout, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build();
        // 排查 key 截断/污染：打印 apiKey 来源长度 + 前 12 后 8 字符（避免泄露完整 key）
        if (apiKey != null) {
            int len = apiKey.length();
            String prefix = len > 12 ? apiKey.substring(0, 12) : apiKey;
            String suffix = len > 8 ? apiKey.substring(len - 8) : "";
            log.info("[OpenAI-Compat] init baseUrl={} model={} apiKey.len={} prefix={} suffix={}",
                    baseUrl, model, len, prefix, suffix);
        } else {
            log.warn("[OpenAI-Compat] init baseUrl={} model={} apiKey=NULL", baseUrl, model);
        }
    }

    private static String safeBodySnippet(Response resp) {
        try {
            if (resp == null || resp.body() == null) {
                return "";
            }

            return resp.peekBody(512).string();
        } catch (Exception ignore) {
            return "";
        }
    }

    /**
     * 单条流的解析状态。
     *
     * <p>⚠ 每条流一个实例：{@link UpstreamThinkingTagSplitter} <b>有状态</b>
     * （跨增量维持「思考态」与被切开的标签残片）⇒ 不可跨流共享。
     */
    static final class StreamState {
        final UpstreamThinkingTagSplitter splitter = new UpstreamThinkingTagSplitter();
        final StringBuilder accumulated = new StringBuilder();
        /** 工具调用分片：同一 index 的 name/arguments 分多个 chunk 到达，按 index 累积 */
        final TreeMap<Integer, ToolCallAccumulator> toolCalls = new TreeMap<>();
        /** 工具环通道：出错时报错帧（老协议通道保持原有行为，不动） */
        boolean toolAware;
        String finishReason;
        long inputTokens;
        long outputTokens;

        List<ToolCallData> toToolCalls() {
            List<ToolCallData> out = new ArrayList<>();
            int seq = 0;
            for (ToolCallAccumulator acc : toolCalls.values()) {
                if (acc.name.isEmpty()) {
                    continue;
                }
                String id = acc.id.isEmpty() ? "call_" + (seq++) : acc.id;
                out.add(new ToolCallData(id, acc.name, acc.arguments.toString()));
            }
            return out;
        }
    }

    /** 单个工具调用的累积态（跨 chunk） */
    static final class ToolCallAccumulator {
        final StringBuilder arguments = new StringBuilder();
        String id = "";
        String name = "";
    }

    @Override
    public void stream(String prompt, String systemPrompt, StreamCallbacks callbacks) {
        runSse(buildRequestBody(prompt, systemPrompt), callbacks, new StreamState());
    }

    /**
     * 工具环通道：完整 messages 数组 + tools。
     *
     * <p>与 {@link #stream} 的差别只有<b>请求体</b>与<b>多两路回调</b>（tool_calls / usage）；
     * SSE 解析、流控、错误处理完全共用。
     */
    @Override
    public void streamChat(List<Message> messages, List<ToolDefinition> tools, StreamCallbacks callbacks) {
        StreamState state = new StreamState();
        state.toolAware = true;
        runSse(buildChatRequestBody(messages, tools), callbacks, state);
    }

    private boolean cancelled() {
        BooleanSupplier check = cancelCheck;
        return check != null && check.getAsBoolean();
    }

    private void runSse(String body, StreamCallbacks callbacks, StreamState state) {        String url = buildChatCompletionsUrl();
        Request request = new Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .post(RequestBody.create(body, JSON))
                .build();

        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failureRef = new AtomicReference<>();
        AtomicBoolean cancelledRef = new AtomicBoolean(false);

        currentEventSource = EventSources.createFactory(httpClient).newEventSource(request,
                new EventSourceListener() {
                    @Override
                    public void onOpen(EventSource eventSource, Response response) {
                        int status = response != null ? response.code() : -1;
                        log.info("[OpenAI-Compat] SSE opened url={} model={} status={}",
                                url, model, status);
                        // OkHttp EventSource 不会把 4xx/5xx 视为 SSE 错误（只调 onOpen、不调 onFailure），
                        // 中间协议错误必须在这里主动 cancel + countDown done，否则会卡到 readTimeout。
                        if (status >= 400) {
                            String bodySnippet = safeBodySnippet(response);
                            log.warn("[OpenAI-Compat] non-2xx status on open, cancel immediately: HTTP {} body={}",
                                    status, bodySnippet);
                            String errMsg = "HTTP " + status + " body=" + bodySnippet;
                            failureRef.set(new RuntimeException(errMsg));
                            if (callbacks != null) {
                                callbacks.onError(new RuntimeException(errMsg));
                            }
                            eventSource.cancel();
                            done.countDown();
                        }
                    }

                    @Override
                    public void onEvent(EventSource eventSource, String id, String type, String data) {
                        if (data == null || data.isEmpty()) {
                            return;
                        }
                        if ("[DONE]".equals(data.trim())) {
                            return;
                        }
                        // 取消标记：用户点停止 ⇒ 中断本轮（不当成错误）
                        if (cancelled()) {
                            cancelledRef.set(true);
                            if (callbacks != null) {
                                callbacks.onCancelled();
                            }
                            eventSource.cancel();
                            done.countDown();
                            return;
                        }
                        handleChunk(data, callbacks, state);
                    }

                    @Override
                    public void onClosed(EventSource eventSource) {
                        log.info("[OpenAI-Compat] SSE closed, accumulatedLen={} toolCalls={}",
                                state.accumulated.length(), state.toolCalls.size());
                        // 零内容关闭 = 上层"空响应"的第一现场：思考态未闭合是已知成因之一
                        // （splitter 把全部正文归入思考通道）⇒ WARN 带上 splitter 状态便于定位。
                        // ⚠ 带工具调用的一轮「正文为空」是正常形态（模型直接要工具）⇒ 不算异常。
                        if (state.accumulated.length() == 0 && state.toolCalls.isEmpty()) {
                            log.warn("[OpenAI-Compat] SSE closed with ZERO content, model={} splitter={}",
                                    model, state.splitter);
                        }
                        // 收尾：把被切开的标签残片交还（否则尾部残片会静默丢失）
                        flushTail(callbacks, state);
                        if (failureRef.get() == null && callbacks != null) {
                            List<ToolCallData> calls = state.toToolCalls();
                            if (!calls.isEmpty()) {
                                callbacks.onToolCalls(calls);
                            }
                            callbacks.onComplete(state.accumulated.toString());
                        }
                        done.countDown();
                    }

                    @Override
                    public void onFailure(EventSource eventSource, Throwable t, Response response) {
                        // 取消导致的断开（IOException: canceled）不是失败
                        if (cancelledRef.get() || cancelled()) {
                            cancelledRef.set(true);
                            if (callbacks != null) {
                                callbacks.onCancelled();
                            }
                            done.countDown();
                            return;
                        }
                        String msg = t != null ? t.toString()
                                : (response != null ? "HTTP " + response.code() + " body="
                                + safeBodySnippet(response) : "unknown error");
                        log.warn("[OpenAI-Compat] SSE failure: {}", msg);
                        Throwable err = t != null ? t : new RuntimeException(msg);
                        failureRef.set(err);
                        if (callbacks != null) {
                            callbacks.onError(err);
                        }
                        done.countDown();
                    }
                });

        // 同步等待 SSE 关闭 / 失败 / 超时
        try {
            if (!done.await(awaitSeconds, TimeUnit.SECONDS)) {
                log.warn("[OpenAI-Compat] stream() timed out waiting for SSE close");
                if (callbacks != null) {
                    callbacks.onError(new RuntimeException("stream await timed out after "
                            + awaitSeconds + "s"));
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (callbacks != null) {
                callbacks.onError(ie);
            }
        } finally {
            currentEventSource = null;
        }
    }

    /**
     * 解析并分发一个 SSE 增量块（package-private：单测直接驱动，无需起网络）。
     *
     * <p>正文（{@code delta.content} 里没被思考标签切走的部分）→ {@code onToken}；
     * 思考（{@code delta.reasoning_content} + 正文里的裸思考标签）→ {@code onThought}。
     * <b>两条通道互不掺杂</b> ⇒ 正文流恒为纯正文，JSON 可直接解析。
     *
     * <p>工具调用（{@code delta.tool_calls}）按 index 累积 ⇒ 整轮结束时由 {@code onToolCalls} 一次性给出。
     */
    void handleChunk(String data, StreamCallbacks callbacks, StreamState state) {
        try {
            JsonCursor root = JsonCursor.of(JsonUtil.parse(data));

            // ── 用量帧（可能没有 choices）──
            parseUsage(root, callbacks, state);

            // ── 网关错误帧：{"error":{...}} ──
            if (state.toolAware) {
                String errText = errorFrameText(root);
                if (errText != null) {
                    log.warn("[OpenAI-Compat] gateway error frame: {}", errText);
                    if (callbacks != null) {
                        callbacks.onError(new RuntimeException(errText));
                    }
                    return;
                }
            }

            JsonCursor choices = root.path("choices");
            if (!choices.isArray() || choices.size() == 0) {
                return;
            }
            JsonCursor choice = choices.at(0);
            JsonCursor delta = choice.path("delta");

            String finish = textOf(choice.path("finish_reason"));
            if (finish != null && !finish.isEmpty()) {
                state.finishReason = finish;
            }

            // ── 正文通道 ──
            JsonCursor contentNode = delta.path("content");
            if (!contentNode.isMissing() && contentNode.value() instanceof String) {
                String token = contentNode.asText();
                if (!token.isEmpty()) {
                    // ⚠ 上游可能把思考过程以**裸标签**塞进正文
                    //   （实测 MiniMax-M2.7：content = "<think>…</think>\n\n收到"）
                    //   ⇒ 思考被当正文推给前端 ⇒ 主群直接显示思考过程。
                    // 这里用 splitter 把思考分流走**独立思考通道**（不再混回正文流）。
                    UpstreamThinkingTagSplitter.Split split = state.splitter.split(token);
                    if (split.hasText()) {
                        state.accumulated.append(split.getText());
                        if (callbacks != null) {
                            callbacks.onToken(split.getText());
                        }
                    }
                    if (split.hasReasoning() && callbacks != null) {
                        callbacks.onThought(split.getReasoning());
                    }
                }
            }

            // ── 思考通道（reasoning_content：minimaxi/M2.7 等模型）──
            JsonCursor reasoningNode = delta.path("reasoning_content");
            if (!reasoningNode.isMissing() && reasoningNode.value() instanceof String) {
                String rt = reasoningNode.asText();
                if (!rt.isEmpty() && callbacks != null) {
                    callbacks.onThought(rt);
                }
            }

            // ── 工具调用通道 ──
            collectToolCalls(delta.path("tool_calls"), state);
        } catch (Exception parseErr) {
            log.warn("[OpenAI-Compat] failed to parse SSE chunk: {} data={}",
                    parseErr.toString(), data.length() > 200 ? data.substring(0, 200) + "..." : data);
        }
    }

    /**
     * 流结束时的收尾：把被切开的标签残片交还（正文残片归正文、思考残片归思考）。
     */
    void flushTail(StreamCallbacks callbacks, StreamState state) {
        UpstreamThinkingTagSplitter.Split tail = state.splitter.flush();
        if (tail.hasText()) {
            state.accumulated.append(tail.getText());
            if (callbacks != null) {
                callbacks.onToken(tail.getText());
            }
        }
        if (tail.hasReasoning() && callbacks != null) {
            callbacks.onThought(tail.getReasoning());
        }
    }

    private void parseUsage(JsonCursor root, StreamCallbacks callbacks, StreamState state) {
        JsonCursor usage = root.path("usage");
        if (usage.isMissing() || usage.isNull()) {
            return;
        }
        long prompt = usage.path("prompt_tokens").asLong(0L);
        long completion = usage.path("completion_tokens").asLong(0L);
        if (prompt > 0 || completion > 0) {
            state.inputTokens = prompt;
            state.outputTokens = completion;
            if (callbacks != null) {
                callbacks.onUsage(prompt, completion);
            }
        }
    }

    /**
     * 错误帧文本（无错误帧返回 null）。
     */
    private static String errorFrameText(JsonCursor root) {
        JsonCursor error = root.path("error");
        if (error.isMissing() || error.isNull()) {
            return null;
        }
        if (error.isObject()) {
            String message = textOf(error.path("message"));
            if (message != null && !message.isEmpty()) {
                return message;
            }
            String type = textOf(error.path("type"));
            return type != null && !type.isEmpty() ? type : "上游返回错误帧";
        }
        String text = textOf(error);
        return text != null && !text.isEmpty() ? text : "上游返回错误帧";
    }

    /**
     * tool_calls 分片累积：同一 index 的 name/arguments 分多个 chunk 到达。
     */
    private static void collectToolCalls(JsonCursor toolDeltas, StreamState state) {
        if (!toolDeltas.isArray()) {
            return;
        }
        int seq = 0;
        for (JsonCursor item : toolDeltas.elements()) {
            int index = (int) item.path("index").asLong(seq);
            ToolCallAccumulator acc = state.toolCalls.computeIfAbsent(index, k -> new ToolCallAccumulator());
            String id = textOf(item.path("id"));
            if (id != null && !id.isEmpty()) {
                acc.id = id;
            }
            JsonCursor fn = item.path("function");
            String name = textOf(fn.path("name"));
            if (name != null && !name.isEmpty()) {
                acc.name = acc.name.isEmpty() ? name : acc.name + name;
            }
            String args = textOf(fn.path("arguments"));
            if (args != null && !args.isEmpty()) {
                acc.arguments.append(args);
            }
            seq++;
        }
    }

    private static String textOf(JsonCursor cursor) {
        if (cursor == null || cursor.isMissing() || cursor.isNull()) {
            return null;
        }
        Object value = cursor.value();
        return value instanceof String ? (String) value : null;
    }

    @Override
    public void stop() {
        // 主动断开当前 SSE 连接（取消标记命中时也会走这条路径）
        EventSource source = currentEventSource;
        if (source != null) {
            source.cancel();
        }
    }

    /**
     * 采样温度（工具环场景常用较低温度；默认 0.7）。
     */
    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    /**
     * 取消标记（流式过程中命中即中断本轮）。
     */
    public void setCancelCheck(BooleanSupplier cancelCheck) {
        this.cancelCheck = cancelCheck;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getModel() {
        return model;
    }

    private String buildChatCompletionsUrl() {
        String u = baseUrl == null ? "" : baseUrl.trim();
        if (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (u.endsWith("/chat/completions")) {
            return u;
        }
        return u + "/chat/completions";
    }

    private String buildRequestBody(String prompt, String systemPrompt) {
        JsonObject root = new JsonObject();
        root.put("model", model);
        root.put("stream", true);
        root.put("temperature", temperature);

        JsonArray messages = new JsonArray();
        root.put("messages", messages);
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            JsonObject sys = new JsonObject();
            sys.put("role", "system");
            sys.put("content", systemPrompt);
            messages.add(sys);
        }
        JsonObject user = new JsonObject();
        user.put("role", "user");
        user.put("content", prompt == null ? "" : prompt);
        messages.add(user);

        return root.toString();
    }

    /**
     * 工具环请求体：完整 messages 数组 + tools 声明 + usage 回传开关。
     *
     * <p>package-private：单测直接断言请求体形态（不依赖网络）。
     */
    String buildChatRequestBody(List<Message> messages, List<ToolDefinition> tools) {
        JsonObject root = new JsonObject();
        root.put("model", model);
        root.put("stream", true);
        root.put("temperature", temperature);

        JsonObject streamOptions = new JsonObject();
        streamOptions.put("include_usage", true);
        root.put("stream_options", streamOptions);

        JsonArray messageArray = new JsonArray();
        root.put("messages", messageArray);
        if (messages != null) {
            for (Message m : messages) {
                if (m != null) {
                    messageArray.add(messageToJson(m));
                }
            }
        }

        if (tools != null && !tools.isEmpty()) {
            JsonArray toolArray = new JsonArray();
            root.put("tools", toolArray);
            for (ToolDefinition def : tools) {
                if (def != null) {
                    toolArray.add(toolToJson(def));
                }
            }
        }

        return root.toString();
    }

    private static JsonObject messageToJson(Message m) {
        JsonObject obj = new JsonObject();
        obj.put("role", m.getRole() == null ? "user" : m.getRole());
        obj.put("content", m.getContent() == null ? "" : m.getContent());

        List<ToolCallData> calls = m.getToolCalls();
        if (calls != null && !calls.isEmpty()) {
            JsonArray callArray = new JsonArray();
            for (ToolCallData call : calls) {
                if (call == null) {
                    continue;
                }
                JsonObject fn = new JsonObject();
                fn.put("name", call.getName());
                fn.put("arguments",
                        call.getArguments() == null || call.getArguments().isBlank() ? "{}" : call.getArguments());
                JsonObject callObj = new JsonObject();
                callObj.put("id", call.getId());
                callObj.put("type", "function");
                callObj.put("function", fn);
                callArray.add(callObj);
            }
            if (!callArray.isEmpty()) {
                obj.put("tool_calls", callArray);
            }
        }

        String toolCallId = m.getToolCallId();
        if (toolCallId != null && !toolCallId.isEmpty()) {
            obj.put("tool_call_id", toolCallId);
        }
        return obj;
    }

    private static JsonObject toolToJson(ToolDefinition def) {
        JsonObject fn = new JsonObject();
        fn.put("name", def.getName());
        fn.put("description", def.getDescription());
        fn.put("parameters", mapToJson(def.getParameters()));

        JsonObject spec = new JsonObject();
        spec.put("type", "function");
        spec.put("function", fn);
        return spec;
    }

    /**
     * Map/List → z-util 的 JsonObject/JsonArray。
     *
     * <p>⚠ {@code JsonObject.put(key, Object)} 对<b>裸 Map</b> 会退化成 Java 的
     * {@code Map.toString()}（产出 {@code {type=function, …}} 这种非法 JSON）⇒ 必须逐层转换。
     */
    private static Object mapToJson(Map<String, Object> map) {
        JsonObject obj = new JsonObject();
        if (map == null) {
            return obj;
        }
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            obj.put(entry.getKey(), toJsonValue(entry.getValue()));
        }
        return obj;
    }

    private static Object toJsonValue(Object value) {
        if (value instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> nested = (Map<String, Object>) value;
            return mapToJson(nested);
        }
        if (value instanceof List) {
            JsonArray array = new JsonArray();
            for (Object item : (List<?>) value) {
                array.add(toJsonValue(item));
            }
            return array;
        }
        return value;
    }
}
