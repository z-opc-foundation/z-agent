package com.zifang.z.agent.llm.agent.tool;

import com.zifang.z.agent.kernel.tool.BaseTool;
import com.zifang.z.agent.kernel.tool.ToolResult;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolLoop} 的行为锁定：工具执行 → 结果回灌 → 模型收尾，以及熔断/取消/步数预算。
 */
class ToolLoopTest {

    @Test
    @DisplayName("模型要工具 → 真执行 → 结果回灌 → 模型给出最终回答")
    void toolCallIsExecutedAndFedBack() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("echo", "{\"x\":\"a.txt\"}", "call_1");
        provider.enqueueText("已读到内容");

        AtomicInteger executed = new AtomicInteger();
        List<String> toolResults = new ArrayList<>();

        String reply = new ToolLoop(provider, List.of(echoTool(executed)))
                .run(List.of(Message.user("读 a.txt")), new ToolLoop.Listener() {
                    @Override
                    public void onToolResult(String id, String name, String content, boolean failed) {
                        toolResults.add(content);
                    }
                });

        assertEquals("已读到内容", reply, "最终回答应是模型收尾那轮的话");
        assertEquals(1, executed.get(), "工具必须真执行一次");
        assertEquals(1, toolResults.size());
        assertTrue(toolResults.get(0).contains("a.txt"), "工具结果要回灌给模型：" + toolResults.get(0));

        // 第二轮模型看到的最后一条必须是 tool 消息（带 tool_call_id）
        List<Message> second = provider.seen.get(1);
        Message last = second.get(second.size() - 1);
        assertEquals("tool", last.getRole());
        assertEquals("call_1", last.getToolCallId(), "工具结果必须带 tool_call_id 才能对上调用");
    }

    @Test
    @DisplayName("未知工具 ⇒ 错误 JSON 回灌，不打断整轮")
    void unknownToolIsFedBackAsError() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("no_such_tool", "{}", "call_x");
        provider.enqueueText("换个方式回答");

        List<String> results = new ArrayList<>();
        String reply = new ToolLoop(provider, List.of(echoTool(new AtomicInteger())))
                .run(List.of(Message.user("hi")), new ToolLoop.Listener() {
                    @Override
                    public void onToolResult(String id, String name, String content, boolean failed) {
                        results.add(content);
                    }
                });

        assertEquals("换个方式回答", reply);
        assertTrue(results.get(0).contains("未知工具"), "未知工具要回灌可读错误：" + results.get(0));
        assertTrue(results.get(0).contains("ok"), "错误回灌是 JSON 形态");
    }

    @Test
    @DisplayName("工具入参不是 JSON ⇒ 错误回灌（模型能自纠）")
    void badArgumentsAreFedBack() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("echo", "不是 JSON", "call_y");
        provider.enqueueText("好");

        List<String> results = new ArrayList<>();
        new ToolLoop(provider, List.of(echoTool(new AtomicInteger())))
                .run(List.of(Message.user("hi")), new ToolLoop.Listener() {
                    @Override
                    public void onToolResult(String id, String name, String content, boolean failed) {
                        results.add(content);
                    }
                });

        assertTrue(results.get(0).contains("不是 JSON 对象"), "坏入参要回灌：" + results.get(0));
    }

    @Test
    @DisplayName("同名同参连续调用达上限 ⇒ 熔断提示（模型换路）")
    void duplicateCallsAreGuarded() {
        ScriptedProvider provider = new ScriptedProvider();
        for (int i = 0; i < 5; i++) {
            provider.enqueueToolCall("echo", "{\"x\":1}", "call_" + i);
        }
        provider.enqueueText("最终");

        List<String> results = new ArrayList<>();
        String reply = new ToolLoop(provider, List.of(echoTool(new AtomicInteger())), 6)
                .run(List.of(Message.user("hi")), new ToolLoop.Listener() {
                });

        assertEquals("最终", reply);
        // 熔断提示是追加进消息流的一条 user 消息（出现在熔断之后的那轮模型输入里）
        boolean guarded = provider.seen.stream().anyMatch(list -> list.stream().anyMatch(m ->
                "user".equals(m.getRole())
                        && m.getContent() != null
                        && m.getContent().contains("连续执行")));
        assertTrue(guarded, "同名同参重复必须给模型换路提示");
    }

    @Test
    @DisplayName("取消 ⇒ STOPPED_TEXT，且不再执行工具")
    void cancelStopsLoop() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueToolCall("echo", "{\"x\":1}", "call_1");

        AtomicInteger executed = new AtomicInteger();
        AtomicInteger stopped = new AtomicInteger();
        String reply = new ToolLoop(provider, List.of(echoTool(executed)), 5, () -> true)
                .run(List.of(Message.user("hi")), new ToolLoop.Listener() {
                    @Override
                    public void onStopped() {
                        stopped.incrementAndGet();
                    }
                });

        assertEquals(ToolLoop.STOPPED_TEXT, reply);
        assertEquals(1, stopped.get(), "取消必须通知监听方");
        assertEquals(0, executed.get(), "取消后不得再执行工具");
    }

    @Test
    @DisplayName("步数预算耗尽 ⇒ 兜底文本（不无限循环）")
    void stepBudgetEndsLoop() {
        ScriptedProvider provider = new ScriptedProvider();
        for (int i = 0; i < 10; i++) {
            provider.enqueueToolCall("echo", "{\"x\":" + i + "}", "call_" + i);
        }

        String reply = new ToolLoop(provider, List.of(echoTool(new AtomicInteger())), 2)
                .run(List.of(Message.user("hi")), null);

        assertTrue(reply.contains("工具步数上限"), "预算耗尽要给出可读收尾：" + reply);
        assertEquals(2, provider.seen.size(), "只跑满预算内的步数");
    }

    @Test
    @DisplayName("流中取消（provider 回调 onCancelled）⇒ STOPPED_TEXT，不是错误文案")
    void providerCancellationEndsLoop() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueCancelled();

        AtomicInteger stopped = new AtomicInteger();
        String reply = new ToolLoop(provider, List.of(echoTool(new AtomicInteger())))
                .run(List.of(Message.user("hi")), new ToolLoop.Listener() {
                    @Override
                    public void onStopped() {
                        stopped.incrementAndGet();
                    }
                });

        assertEquals(ToolLoop.STOPPED_TEXT, reply);
        assertEquals(1, stopped.get());
    }

    @Test
    @DisplayName("工具定义随轮次带给模型（模型才知道能调什么）")
    void toolDefinitionsArePassedToModel() {
        ScriptedProvider provider = new ScriptedProvider();
        provider.enqueueText("好的");

        new ToolLoop(provider, List.of(echoTool(new AtomicInteger())))
                .run(List.of(Message.user("hi")), null);

        List<ToolDefinition> defs = provider.seenTools.get(0);
        assertEquals(1, defs.size());
        assertEquals("echo", defs.get(0).getName());
        assertTrue(defs.get(0).getParameters().containsKey("properties"));
    }

    // ── helpers ──

    /** 脚本化 provider：按队列依次返回「工具调用」或「纯文本」 */
    private static final class ScriptedProvider implements LlmStreamProvider {
        private final List<Object> turns = new ArrayList<>();
        final List<List<Message>> seen = new ArrayList<>();
        final List<List<ToolDefinition>> seenTools = new ArrayList<>();

        void enqueueToolCall(String name, String args, String id) {
            turns.add(new ToolCallData(id, name, args));
        }

        void enqueueText(String text) {
            turns.add(text);
        }

        /** 取消标记：provider 回调 onCancelled */
        void enqueueCancelled() {
            turns.add(CANCELLED);
        }

        private static final Object CANCELLED = new Object();

        @Override
        public void stream(String prompt, String systemPrompt, StreamCallbacks callbacks) {
            callbacks.onComplete("");
        }

        @Override
        public void streamChat(List<Message> messages, List<ToolDefinition> tools, StreamCallbacks callbacks) {
            seen.add(new ArrayList<>(messages));
            seenTools.add(tools);
            if (turns.isEmpty()) {
                callbacks.onComplete("");
                return;
            }
            Object turn = turns.remove(0);
            if (turn == CANCELLED) {
                callbacks.onCancelled();
                callbacks.onComplete("");
            } else if (turn instanceof ToolCallData) {
                callbacks.onToolCalls(List.of((ToolCallData) turn));
                callbacks.onComplete("");
            } else {
                String text = (String) turn;
                callbacks.onToken(text);
                callbacks.onComplete(text);
            }
        }

        @Override
        public void stop() {
        }
    }

    /** 回声工具：把入参原样吐出来 */
    private static BaseTool echoTool(AtomicInteger counter) {
        return new BaseTool("echo", "回声") {
            @Override
            protected ToolResult doExecute(Map<String, Object> arguments) {
                counter.incrementAndGet();
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("ok", true);
                payload.put("echo", String.valueOf(arguments.get("x")));
                return ToolResult.text(String.valueOf(payload));
            }
        };
    }
}
