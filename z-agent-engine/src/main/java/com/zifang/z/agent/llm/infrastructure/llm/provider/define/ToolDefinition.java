package com.zifang.z.agent.llm.infrastructure.llm.provider.define;

import com.zifang.z.agent.kernel.tool.BaseTool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具定义 —— 送给模型看的那一份工具说明（OpenAI function 语义）。
 *
 * <p>引擎侧的工具能力由两块组成：
 * <ul>
 *   <li>{@link ToolDefinition}：工具的<b>声明面</b>（名字/描述/入参 schema）；</li>
 *   <li>{@link com.zifang.z.agent.llm.agent.tool.ToolLoop}：工具的<b>执行面</b>
 *       （模型要调工具 → 真执行 → 结果回灌 → 再问模型）。</li>
 * </ul>
 *
 * <p>入参 schema 来自内核工具 SPI（{@link BaseTool#getSchema()}），本类负责把它整成
 * <b>网关能吃</b>的形态：
 * <ul>
 *   <li>缺 {@code items} 的 array 类型补 {@code items:{type:string}}（不少网关直接 400）；</li>
 *   <li>名字/描述里的<b>孤立代理对</b>与 C0 控制符清掉（网关会拒收，实测直接报错）。</li>
 * </ul>
 */
public final class ToolDefinition {

    private final String name;
    private final String description;
    private final Map<String, Object> parameters;

    public ToolDefinition(String name, String description, Map<String, Object> parameters) {
        this.name = sanitize(name);
        this.description = sanitize(description);
        this.parameters = parameters != null ? parameters : new LinkedHashMap<>();
    }

    /**
     * 内核工具 → 工具定义。
     */
    public static ToolDefinition of(BaseTool tool) {
        if (tool == null) {
            return null;
        }
        String description = tool.getDescription() == null ? tool.getName() : tool.getDescription();
        return new ToolDefinition(tool.getName(), description, parametersOf(tool.getSchema()));
    }

    /**
     * 工具清单 → 工具定义清单（跳过 null 工具）。
     */
    public static List<ToolDefinition> ofAll(List<BaseTool> tools) {
        List<ToolDefinition> out = new ArrayList<>();
        if (tools == null) {
            return out;
        }
        for (BaseTool tool : tools) {
            ToolDefinition def = of(tool);
            if (def != null && !def.getName().isEmpty()) {
                out.add(def);
            }
        }
        return out;
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public Map<String, Object> getParameters() {
        return parameters;
    }

    /**
     * 整成 OpenAI 的 JSON Schema 形态：{@code {"type":"object","properties":{…},"required":[…]}}。
     */
    static Map<String, Object> parametersOf(Map<String, Object> schema) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        Map<String, Object> props = new LinkedHashMap<>();
        List<Object> required = new ArrayList<>();
        if (schema != null) {
            Object properties = schema.get("properties");
            if (properties instanceof Map) {
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) properties).entrySet()) {
                    Object node = schemaNode(entry.getValue());
                    if (node instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> nodeMap = (Map<String, Object>) node;
                        if ("array".equals(nodeMap.get("type")) && !nodeMap.containsKey("items")) {
                            Map<String, Object> items = new LinkedHashMap<>();
                            items.put("type", "string");
                            nodeMap.put("items", items);
                        }
                    }
                    props.put(sanitize(String.valueOf(entry.getKey())), node);
                }
            }
            Object requiredObj = schema.get("required");
            if (requiredObj instanceof List) {
                for (Object name : (List<?>) requiredObj) {
                    if (name != null) {
                        required.add(sanitize(String.valueOf(name)));
                    }
                }
            }
        }
        params.put("properties", props);
        params.put("required", required);
        return params;
    }

    /**
     * 参数定义可能是嵌套 Map（object/array schema），原样透传；标量兜底成字符串类型。
     */
    private static Object schemaNode(Object value) {
        if (value instanceof Map) {
            return value;
        }
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("type", "string");
        return fallback;
    }

    /**
     * 网关会拒孤立代理对（半截 emoji）与 C0 控制符，序列化前统一清洗。
     */
    public static String sanitize(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                    sb.append(c).append(s.charAt(i + 1));
                    i += 2;
                    continue;
                }
                i++;
                continue;
            }
            if (Character.isLowSurrogate(c)) {
                i++;
                continue;
            }
            if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') {
                i++;
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return "ToolDefinition{name='" + name + "'}";
    }
}
