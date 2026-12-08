package com.zifang.z.agent.llm.infrastructure.llm.provider.define;

import com.zifang.z.agent.llm.infrastructure.events.Message;
import com.zifang.z.agent.llm.infrastructure.events.ToolCallData;
import com.zifang.z.agent.llm.infrastructure.llm.events.LlmProviderStreamEvents;

import java.util.List;

/**
 * LLM stream provider — abstracts the streaming protocol for different LLM backends.
 *
 * <p><b>正文 / 思考分通道（2026-10-25）</b>：上游模型的思考过程（{@code delta.reasoning_content}，
 * 或上游把思考以裸标签塞进 {@code delta.content}）走 {@link StreamCallbacks#onThought(String)}，
 * <b>不再</b>混进 {@link StreamCallbacks#onToken(String)} 的正文流。
 *
 * <p><b>为什么必须分</b>（生产实测）：老协议把思考以无闭合的 {@code "[REASONING:]"} 前缀塞进正文流，
 * 而上游 content / reasoning_content <b>交替</b>下发 ⇒ 思考块会插进 JSON 的<b>键名/值中间</b>
 * （实测原文：{@code {"dispa[REASONING:]。tches":[{"target":"智能助手",…}]}}）⇒
 * 标记不携带边界，事后<b>无法</b>从合并流里还原 ⇒ 下游 JSON 解析必失败
 * （{@code IllegalArgumentException: Invalid key}）⇒ 群聊零回复。
 */
public interface LlmStreamProvider {

    /**
     * legacy 行内推理标记前缀（<b>无闭合</b>）——仅供兼容层使用，见 {@link #legacyInlineReasoning(StreamCallbacks)}。
     *
     * <p>新代码<b>不要</b>再往正文流里拼这个前缀：它是老协议的化石，
     * 留着只会让「思考插进 JSON 键名中间」的老坑复发。
     */
    String LEGACY_INLINE_REASONING_PREFIX = "[REASONING:]";

    /**
     * Start a stream call.
     */
    void stream(String prompt, String systemPrompt, StreamCallbacks callbacks);

    /**
     * 带工具清单的一轮对话：完整 {@code messages} 数组 + {@code tools}（OpenAI Chat Completions 语义）。
     *
     * <p><b>默认实现 = 降级到 prompt 通道</b>（消息压成一段文本、工具被丢弃）：
     * 老 provider 只认 {@code prompt + systemPrompt}，不能因新增能力就编译不过或运行即炸。
     * 需要真工具能力的 provider（如 OpenAI 兼容流）覆写本方法。
     */
    default void streamChat(List<Message> messages, List<ToolDefinition> tools, StreamCallbacks callbacks) {
        stream(flattenPrompt(messages), extractSystemPrompt(messages), callbacks);
    }

    /**
     * Stop a running stream.
     */
    void stop();

    /**
     * 把消息数组压成单段 prompt（{@code [role]\n内容} 逐块拼接）—— prompt 通道的通用降级形态。
     */
    static String flattenPrompt(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Message m : messages) {
            if (m == null) {
                continue;
            }
            String role = m.getRole();
            if ("system".equalsIgnoreCase(role)) {
                continue;
            }
            if (m.getContent() != null && !m.getContent().isEmpty()) {
                if (sb.length() > 0) {
                    sb.append("\n\n");
                }
                sb.append("[").append(role == null ? "user" : role).append("]\n")
                        .append(m.getContent());
            }
        }
        return sb.toString();
    }

    /**
     * 抽取消息数组里的 system 段（多段以空行分隔）。
     */
    static String extractSystemPrompt(List<Message> messages) {
        if (messages == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Message m : messages) {
            if (m == null) {
                continue;
            }
            if ("system".equalsIgnoreCase(m.getRole()) && m.getContent() != null) {
                if (sb.length() > 0) {
                    sb.append("\n\n");
                }
                sb.append(m.getContent());
            }
        }
        return sb.toString();
    }

    /**
     * Stream callbacks.
     */
    interface StreamCallbacks {
        void onToken(String token);

        void onComplete(String fullText);

        void onError(Throwable error);

        /**
         * 独立推理通道：上游模型的思考增量。
         *
         * <p><b>默认实现 = 丢弃</b> ⇒ 默认消费方拿到的正文流是<b>纯正文</b>（可被 JSON 解析），
         * 且既有实现方（只实现 {@code onToken/onComplete/onError}）<b>无需改动即可编译</b>。
         *
         * <p>需要思考内容的消费方覆写本方法即可；
         * 需要 legacy 合并流（正文里带无闭合的 {@code "[REASONING:]"} 标记）的消费方，
         * 用 {@link LlmStreamProvider#legacyInlineReasoning(StreamCallbacks)} 兼容层包一层。
         */
        default void onThought(String thought) {
            // 默认丢弃：正文流保持纯正文（下游 JSON 解析不再被思考碎片打断）
        }

        /**
         * 本轮模型给出的工具调用（<b>整轮结束时一次性给出</b>：工具名与入参要攒齐才知道）。
         *
         * <p>默认实现 = 丢弃 ⇒ 只关心正文的消费方零改动即可编译。
         */
        default void onToolCalls(List<ToolCallData> calls) {
            // 默认丢弃：本轮没有工具调用
        }

        /**
         * 本轮 token 用量（上游 usage 帧到达时给出；没有 usage 的网关不会触发）。
         */
        default void onUsage(long inputTokens, long outputTokens) {
            // 默认忽略
        }

        /**
         * 本轮被取消（用户点停止 / 上游取消标记命中）—— 与 {@link #onError} 区分开：
         * 取消不是失败，消费方通常要回「已停止生成」而不是错误文案。
         */
        default void onCancelled() {
            // 默认忽略
        }
    }

    /**
     * 兼容层：把独立推理通道<b>回灌</b>成 legacy 行内标记（正文流里带无闭合的 {@code "[REASONING:]"}）。
     *
     * <p>给「确实依赖老协议」的消费方用：它包一层后，思考又会以
     * {@code onToken("[REASONING:]" + thought)} 的形式回到正文流，
     * 行为与 2026-10-25 之前<b>逐字一致</b>。
     *
     * <p>典型用法（消费方侧）：
     * <pre>{@code
     * provider.stream(prompt, sys, LlmStreamProvider.legacyInlineReasoning(myCallbacks));
     * }</pre>
     *
     * <p><b>注意</b>：走这条路的正文流<b>不可</b>直接喂 JSON 解析器（老坑原样存在），
     * 仅供「正文 + 思考混排展示」的老消费方过渡使用。
     *
     * @param delegate 真正的消费方回调（思考会被回灌进它的 {@code onToken}）
     * @return 包装后的回调
     */
    static StreamCallbacks legacyInlineReasoning(StreamCallbacks delegate) {
        if (delegate == null) {
            return null;
        }
        return new StreamCallbacks() {
            @Override
            public void onToken(String token) {
                delegate.onToken(token);
            }

            @Override
            public void onComplete(String fullText) {
                delegate.onComplete(fullText);
            }

            @Override
            public void onError(Throwable error) {
                delegate.onError(error);
            }

            @Override
            public void onThought(String thought) {
                if (thought != null && !thought.isEmpty()) {
                    delegate.onToken(LEGACY_INLINE_REASONING_PREFIX + thought);
                }
            }
        };
    }
}
