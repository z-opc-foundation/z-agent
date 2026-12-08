package com.zifang.z.agent.llm.agent.tool;

import com.zifang.util.json.JsonUtil;
import com.zifang.z.agent.kernel.tool.BaseTool;
import com.zifang.z.agent.kernel.tool.ToolResult;
import com.zifang.z.agent.llm.infrastructure.events.Message;
import com.zifang.z.agent.llm.infrastructure.events.ToolCallData;
import com.zifang.z.agent.llm.infrastructure.llm.provider.define.LlmStreamProvider;
import com.zifang.z.agent.llm.infrastructure.llm.provider.define.ToolDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 工具环（ReAct 的 Act 半边）：模型要调工具 → 真执行 → 结果回灌模型 → 再问模型，直到模型给出最终回答。
 *
 * <p><b>为什么在引擎里</b>：工具调用是<b>协议能力</b>（模型回 {@code tool_calls}、工具结果回灌），
 * 不是某个业务的私有流程。手写一份并行实现会让「协议解析 / 错误回灌 / 熔断 / 取消」这些语义
 * 在多处漂移 ⇒ 本类是引擎侧的唯一实现，业务侧只负责<b>装配工具</b>与<b>把事件翻译成自己的形态</b>。
 *
 * <p><b>边界</b>：本类只管「跑一轮带工具的对话」——
 * 审批闸、会话模式、工具集裁剪等业务关切由调用方在<b>装配工具</b>时解决（工具自己内部就能拒绝）；
 * 事件翻译（SSE 帧、业务事件）也在调用方。
 *
 * <p><b>工程兜底</b>：
 * <ul>
 *   <li><b>步数预算</b>：超过 {@link #DEFAULT_MAX_STEPS} 强制收尾（防失控烧 token）；</li>
 *   <li><b>重复调用熔断</b>：同名同参连续 {@link #DUPLICATE_CALL_LIMIT} 次 ⇒ 告知模型换路
 *       （模型卡死循环时给它一次自纠机会，步数预算兜底）；</li>
 *   <li><b>错误回灌</b>：未知工具 / 入参不是 JSON / 工具抛异常 ⇒ 折成错误 JSON 回灌给模型自纠，
 *       而不是打断整轮；</li>
 *   <li><b>取消</b>：每步与每次工具调用前检查取消标记。</li>
 * </ul>
 */
public class ToolLoop {

    /** 默认最大工具步数（防失控烧 token）；上限之外的步强制收尾 */
    public static final int DEFAULT_MAX_STEPS = 16;
    /** 同名同参连续调用达该次数即熔断（模型卡死循环的工程兜底） */
    public static final int DUPLICATE_CALL_LIMIT = 3;
    /** 回合被取消时的收尾文本 */
    public static final String STOPPED_TEXT = "已停止生成";

    /**
     * 回合监听：调用方把这里的事件翻译成自己的形态（SSE 帧、业务事件、埋点）。
     */
    public interface Listener {
        default void onText(String delta) {
        }

        default void onThought(String delta) {
        }

        /** 工具开始执行（入参已收集齐） */
        default void onToolCall(String id, String name, String inputJson) {
        }

        /** 工具执行完毕（content 为回灌模型的正文） */
        default void onToolResult(String id, String name, String content, boolean failed) {
        }

        /** 本轮累计 token 用量（工具环多轮调用求和，回合收尾时给一次） */
        default void onUsage(long inputTokens, long outputTokens) {
        }

        /** 回合被用户停止（不再回灌、也不再执行后续工具） */
        default void onStopped() {
        }
    }

    private final LlmStreamProvider provider;
    private final List<BaseTool> tools;
    private final List<ToolDefinition> toolDefinitions;
    private final int maxSteps;
    /** 取消标记（用户点停止）：非空时每步/每次工具调用前检查 */
    private final BooleanSupplier cancelCheck;

    public ToolLoop(LlmStreamProvider provider, List<BaseTool> tools) {
        this(provider, tools, DEFAULT_MAX_STEPS, null);
    }

    public ToolLoop(LlmStreamProvider provider, List<BaseTool> tools, int maxSteps) {
        this(provider, tools, maxSteps, null);
    }

    public ToolLoop(LlmStreamProvider provider, List<BaseTool> tools, int maxSteps,
                    BooleanSupplier cancelCheck) {
        this.provider = provider;
        this.tools = tools == null ? List.of() : tools;
        this.toolDefinitions = ToolDefinition.ofAll(this.tools);
        this.maxSteps = Math.max(1, maxSteps);
        this.cancelCheck = cancelCheck;
    }

    public List<ToolDefinition> getToolDefinitions() {
        return toolDefinitions;
    }

    private boolean cancelled() {
        return cancelCheck != null && cancelCheck.getAsBoolean();
    }

    /**
     * 跑完一轮对话（含工具循环），返回最终给用户的文本。
     *
     * @param seed 本轮 seed 消息（system / 历史 / 本轮 user）
     * @return 最终文本；错误时带说明文本
     */
    public String run(List<Message> seed, Listener listener) {
        Listener l = listener != null ? listener : new Listener() {
        };
        List<Message> messages = new ArrayList<>(seed == null ? List.of() : seed);
        StringBuilder lastError = new StringBuilder();
        // 同名同参连续调用计数（跨步有效）：模型卡死循环的工程兜底
        String lastSignature = null;
        int duplicateCount = 0;
        // 工具环多轮调用的 token 用量累计（收尾时回灌一次）
        long inputTokens = 0L;
        long outputTokens = 0L;

        for (int step = 0; step < maxSteps; step++) {
            if (cancelled()) {
                l.onStopped();
                return STOPPED_TEXT;
            }
            Turn turn;
            try {
                turn = callModel(messages, l);
            } catch (Exception e) {
                turn = Turn.failed(e.toString());
            }
            if (turn.cancelled) {
                // 用户中途停止：不当失败，回「已停止生成」
                l.onStopped();
                return STOPPED_TEXT;
            }
            inputTokens += turn.inputTokens;
            outputTokens += turn.outputTokens;
            if (turn.error != null && turn.toolCalls.isEmpty()) {
                // 第一步就失败（配额/网关/参数）直接报错语义；中途失败给收尾说明
                String text = messages.size() == seedSize(seed)
                        ? "❌ 模型调用失败：" + firstStepErrorText(turn.error)
                        : "本轮未得出最终回答，已达到工具步数上限（调用失败：" + turn.error + "）。";
                l.onText(text);
                l.onUsage(inputTokens, outputTokens);
                return text;
            }
            if (turn.toolCalls.isEmpty()) {
                // 收尾：模型给出最终回答
                l.onUsage(inputTokens, outputTokens);
                return turn.text;
            }

            // 本步携带的正文先入历史（可能为空串）
            messages.add(Message.assistantWithToolCalls(turn.text, turn.toolCalls));

            String duplicateGuard = null;
            for (ToolCallData call : turn.toolCalls) {
                if (cancelled()) {
                    l.onStopped();
                    return STOPPED_TEXT;
                }
                l.onToolCall(call.getId(), call.getName(), call.getArguments());
                Executed executed = execute(call);
                l.onToolResult(call.getId(), call.getName(), executed.content, executed.failed);
                messages.add(Message.tool(executed.content, call.getId()));

                String signature = call.getName() + "|" + call.getArguments();
                duplicateCount = signature.equals(lastSignature) ? duplicateCount + 1 : 1;
                lastSignature = signature;
                if (duplicateCount >= DUPLICATE_CALL_LIMIT) {
                    duplicateGuard = signature;
                    break;
                }
            }

            if (duplicateGuard != null) {
                // 熔断：不退出工具环，先告知模型重复了，给它一次换路的机会；
                // 若持续重复，步数预算会兜底
                messages.add(Message.user("工具 " + duplicateGuard.split("\\|", 2)[0]
                        + " 已用完全相同参数连续执行 " + DUPLICATE_CALL_LIMIT
                        + " 次，结果不会变化。请基于以上结果直接回答，不要再次调用。"));
            }
        }

        // 步数预算耗尽：兜底文本同样走监听器（正常收尾文本已按增量发过，不重复）
        String fallback = "本轮未得出最终回答，已达到工具步数上限"
                + (lastError.isEmpty() ? "" : "（期间有调用失败：" + lastError + "）") + "。";
        l.onText(fallback);
        l.onUsage(inputTokens, outputTokens);
        return fallback;
    }

    private static int seedSize(List<Message> seed) {
        return seed == null ? 0 : seed.size();
    }

    /**
     * 一轮模型调用：正文/思考实时透传，工具调用与用量在轮末收集。
     */
    private Turn callModel(List<Message> messages, Listener l) {
        StringBuilder text = new StringBuilder();
        Turn turn = new Turn();
        provider.streamChat(messages, toolDefinitions, new LlmStreamProvider.StreamCallbacks() {
            @Override
            public void onToken(String token) {
                if (token == null || token.isEmpty()) {
                    return;
                }
                text.append(token);
                l.onText(token);
            }

            @Override
            public void onThought(String thought) {
                if (thought != null && !thought.isEmpty()) {
                    l.onThought(thought);
                }
            }

            @Override
            public void onToolCalls(List<ToolCallData> calls) {
                turn.toolCalls = calls == null ? List.of() : calls;
            }

            @Override
            public void onUsage(long inputTokens, long outputTokens) {
                turn.inputTokens += inputTokens;
                turn.outputTokens += outputTokens;
            }

            @Override
            public void onComplete(String fullText) {
                // 正文已由 onToken 逐块收集
            }

            @Override
            public void onCancelled() {
                turn.cancelled = true;
            }

            @Override
            public void onError(Throwable error) {
                turn.error = error == null ? "未知错误" : error.toString();
            }
        });
        turn.text = text.toString();
        return turn;
    }

    /**
     * 首步失败文案：网关拒收带工具的请求时给出可操作出口。
     *
     * <p>不少兼容网关不认请求里的 tools 字段（直接 400），此时整轮只能纯对话；
     * 与其只抛 HTTP 码，不如把「网关不支持工具调用」这件事说清楚。
     */
    static String firstStepErrorText(String error) {
        String text = error == null ? "" : error;
        if (text.contains("HTTP 4")) {
            return text + "（若当前模型网关不支持工具调用，可在配置里关掉工具开关退回纯对话）";
        }
        return text;
    }

    /**
     * 单个工具调用执行：未知工具 / 入参解析失败 / 执行异常都折成错误 JSON 回灌。
     */
    private Executed execute(ToolCallData call) {
        BaseTool tool = null;
        for (BaseTool candidate : tools) {
            if (candidate.getName().equals(call.getName())) {
                tool = candidate;
                break;
            }
        }
        if (tool == null) {
            return errorResult("未知工具: " + call.getName()
                    + "。可用工具以本轮 tools 清单为准，不要自行编造。");
        }
        // parseToMap 对非 JSON 文本不抛异常而是静默回空 Map，会吞掉坏入参——
        // 先按形态拦截，让模型有机会自纠
        String trimmed = call.getArguments() == null ? "" : call.getArguments().trim();
        Map<String, Object> args;
        if (trimmed.isEmpty()) {
            args = Map.of();
        } else if (!trimmed.startsWith("{")) {
            return errorResult("工具入参不是 JSON 对象: " + call.getArguments());
        } else {
            try {
                args = JsonUtil.parseToMap(trimmed);
                if (args == null) {
                    return errorResult("工具入参不是 JSON 对象: " + call.getArguments());
                }
            } catch (Exception e) {
                return errorResult("工具入参 JSON 解析失败: " + e.getMessage()
                        + "；原始入参=" + call.getArguments());
            }
        }
        try {
            ToolResult result = tool.execute(args);
            String content = result.getContent() == null ? "" : result.getContent();
            return new Executed(content, result.isError());
        } catch (Exception e) {
            return errorResult("工具执行异常: " + e.getMessage());
        }
    }

    private static Executed errorResult(String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("error", message);
        return new Executed(JsonUtil.toJson(payload), true);
    }

    /** 一轮模型调用的聚合结果 */
    private static final class Turn {
        private String text = "";
        private List<ToolCallData> toolCalls = List.of();
        private String error;
        private long inputTokens;
        private long outputTokens;
        private boolean cancelled;

        static Turn failed(String error) {
            Turn turn = new Turn();
            turn.error = error;
            return turn;
        }
    }

    private static final class Executed {
        private final String content;
        private final boolean failed;

        private Executed(String content, boolean failed) {
            this.content = content;
            this.failed = failed;
        }
    }
}
