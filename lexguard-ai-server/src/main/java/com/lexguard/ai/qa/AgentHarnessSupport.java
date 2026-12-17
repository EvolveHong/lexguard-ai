package com.lexguard.ai.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 问答 Agent Harness 确定性支撑组件（对标 Claude Code QueryEngine + DeepSeek Harness BlockAssembler）：
 * - 工具可读中文标签与入参摘要；
 * - 按工具返回真实事实动态构造 {@code <system-reminder>} 紧贴注入下一跳 tool_result；
 * - 历史轮次工具返回微压缩（Micro-compaction）：剥离临时 reminder、压缩冗长 JSON 载荷，同时保持 tool_call_id 协议完整；
 * - Loop Guard 签名计算。
 */
public final class AgentHarnessSupport {

    /** 历史轮次工具返回触发微压缩的字符阈值：低于该长度原文保留，超过则压缩为结构化摘要存根 */
    private static final int MEMORY_COMPACT_THRESHOLD_CHARS = 600;

    private AgentHarnessSupport() {
    }

    /**
     * 单个 MCP 工具原始返回经结构化解析后的结果四元组。
     *
     * @param status         前端工具卡片状态码：{@code OK}（命中）、{@code EMPTY}（零命中/未查到）、{@code BLOCKED}（ABAC 越权拦截）、{@code ERROR}（调用异常）
     * @param summary        供前端工具条一行展示的中文核心摘要
     * @param systemReminder 紧贴注入下一跳 LLM {@code tool_result} 尾部的防幻觉/防越权强提醒（不入多轮记忆）
     * @param retrievedLaws  仅当调用 {@code searchActiveLaws} 命中时提取的标准法条卡片列表，用于前端来源展示与会话溯源审计
     */
    public record ToolResultAnalysis(String status,
                                     String summary,
                                     String systemReminder,
                                     List<Map<String, Object>> retrievedLaws) {
    }

    /**
     * 剥离 MCP Client 可能附加的前缀，提取标准工具短名（如 searchActiveLaws）。
     */
    public static String shortToolName(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return "";
        }
        String trimmed = fullName.trim();
        for (String known : List.of("searchCases", "searchActiveLaws", "searchCaseNotes", "queryPersonGraph", "queryPersonZoneStatus")) {
            if (trimmed.equals(known) || trimmed.endsWith("_" + known) || trimmed.endsWith("/" + known)) {
                return known;
            }
        }
        return trimmed;
    }

    /** 将工具名映射为前端交错块卡片展示的中文操作标题 */
    public static String toolChineseLabel(String toolName) {
        return switch (shortToolName(toolName)) {
            case "searchCases" -> "检索授权案件目录";
            case "searchActiveLaws" -> "检索现行权威法条";
            case "searchCaseNotes" -> "检索本案审讯笔录";
            case "queryPersonGraph" -> "查询人员关系图谱";
            case "queryPersonZoneStatus" -> "核查办案区入出区状态";
            default -> "调用外部工具 " + toolName;
        };
    }

    /** 判断指定工具是否为现行法条检索工具（用于驱动法条卡片收集与合规溯源审计标记） */
    public static boolean isLawSearchTool(String toolName) {
        return "searchActiveLaws".equals(shortToolName(toolName));
    }

    /**
     * 计算工具调用规范签名（{@code 短名#去空白入参}），供 Loop Guard 识别同一 Turn 内重复无进展空转调用。
     * 去除入参 JSON 中所有空白字符，避免模型仅因换行/空格格式不同而绕过重复检测。
     */
    public static String toolCallSignature(AssistantMessage.ToolCall tc) {
        if (tc == null) {
            return "";
        }
        String compactArgs = tc.arguments().replaceAll("\\s+", "");
        return shortToolName(tc.name()) + "#" + compactArgs;
    }

    /**
     * 将 JSON 工具入参格式化为前端易读摘要（如 lawName=刑事诉讼法 · articleNo=第二百九十二条）。
     */
    public static String formatArgsPreview(String rawArgs, ObjectMapper mapper) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return "无参数";
        }
        try {
            JsonNode node = mapper.readTree(rawArgs);
            if (node != null && node.isObject()) {
                List<String> parts = new ArrayList<>();
                for (Map.Entry<String, JsonNode> entry : node.properties()) {
                    String val = entry.getValue().isValueNode()
                            ? entry.getValue().asText("").trim()
                            : entry.getValue().toString();
                    if (!val.isEmpty()) {
                        parts.add(entry.getKey() + "=" + val);
                    }
                }
                if (!parts.isEmpty()) {
                    return String.join(" · ", parts);
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 入参直接截取原文展示
        }
        String clean = rawArgs.replaceAll("\\s+", " ").trim();
        return clean.length() > 140 ? clean.substring(0, 140) + "..." : clean;
    }

    /**
     * 解包 Spring AI MCP Client 可能包在 TextContent 数组 [{"text":"{...}"}] 中的内层文本。
     */
    public static String unwrapMcpTextContent(String rawOutput, ObjectMapper mapper) {
        if (rawOutput == null || rawOutput.isBlank()) {
            return "";
        }
        try {
            JsonNode root = mapper.readTree(rawOutput);
            if (root.isArray() && !root.isEmpty() && root.get(0).has("text")) {
                String inner = root.get(0).path("text").asText("");
                if (!inner.isBlank()) {
                    return inner;
                }
            }
        } catch (Exception ignored) {
            // 原样返回
        }
        return rawOutput;
    }

    /**
     * 解析 MCP 工具返回 JSON，提取前端状态/摘要、引用法条卡片，并生成紧贴工具结果的 <system-reminder>。
     */
    public static ToolResultAnalysis analyzeToolResult(String toolName, String rawOutput, ObjectMapper mapper) {
        String shortName = shortToolName(toolName);
        if (rawOutput == null || rawOutput.isBlank()) {
            return new ToolResultAnalysis(
                    "EMPTY",
                    "工具返回为空",
                    "工具返回为空，严禁凭记忆编造事实或法条。",
                    List.of()
            );
        }

        try {
            // 先剥离 MCP TextContent 外壳数组，再按 JSON 树解析具体业务语义
            String unwrapped = unwrapMcpTextContent(rawOutput, mapper);
            JsonNode root = mapper.readTree(unwrapped);

            // 通用拦截分支 1：下游工具或代理返回显式 error 字段
            if (root.has("error") && !root.path("error").asText("").isBlank()) {
                String err = root.path("error").asText();
                return new ToolResultAnalysis(
                        "ERROR",
                        "调用异常：" + err,
                        "工具调用返回错误（" + err + "），严禁编造缺失数据或法条，请如实向民警说明服务暂不可用。",
                        List.of()
                );
            }

            // 通用拦截分支 2：biz-server ABAC 权限校验拒绝（如跨派出所/非主办人越权查案）
            if (root.has("authorized") && !root.path("authorized").asBoolean(true)) {
                String msg = root.path("message").asText("权限不足，ABAC 拦截");
                return new ToolResultAnalysis(
                        "BLOCKED",
                        "ABAC 拦截：" + msg,
                        "当前民警无权访问该案件涉密数据（" + msg + "）。必须直接明确告知权限受限，严禁推测或编造任何案情细节。",
                        List.of()
                );
            }

            // 通用拦截分支 3：按精确编号查询但目标实体不存在
            if (root.has("found") && !root.path("found").asBoolean(true)) {
                String msg = root.path("message").asText("未找到指定案件");
                return new ToolResultAnalysis(
                        "EMPTY",
                        msg,
                        msg + "。请如实告知民警核对案件编号，严禁编造案情。",
                        List.of()
                );
            }

            // 分工具语义解析：案件目录检索（防侧信道存在性探测 + 严禁拿无关界面焦点案件顶替）
            if ("searchCases".equals(shortName)) {
                int count = root.path("cases").isArray() ? root.path("cases").size() : root.path("totalHits").asInt(0);
                if (count > 0) {
                    List<String> labels = new ArrayList<>();
                    for (JsonNode c : root.get("cases")) {
                        labels.add(c.path("caseId").asText("") + " " + c.path("caseName").asText(""));
                    }
                    String summary = "命中 " + count + " 起授权案件（" + String.join("、", labels) + "）";
                    String reminder = "已获取授权案件的真实 caseId。若用户同时要求查入出区状态或笔录内容，请使用命中的准确 caseId 继续调用对应详情工具。";
                    return new ToolResultAnalysis("OK", summary, reminder, List.of());
                }
                String summary = "当前权限范围内未查到匹配案件 (0 起)";
                String reminder = "在当前登录民警的权限范围内未查到匹配该名称或关键词的案件。请直接如实告知民警当前权限范围内未查到该案（切勿臆测或暗示其他单位是否存在该案，也严禁拿无关的界面焦点案件数据充数）；如需核验具体案件权限，可请民警提供准确案件编号。";
                return new ToolResultAnalysis("EMPTY", summary, reminder, List.of());
            }

            // 分工具语义解析：现行法条检索（0 命中注入闭卷零幻觉强拒答红线；命中则提取法条来源卡片）
            if ("searchActiveLaws".equals(shortName)) {
                int totalHits = root.path("totalHits").asInt(root.path("laws").isArray() ? root.path("laws").size() : 0);
                String filterNote = root.path("filterNote").asText("").trim();
                List<Map<String, Object>> laws = new ArrayList<>();
                if (root.has("laws") && root.get("laws").isArray()) {
                    for (JsonNode item : root.get("laws")) {
                        Map<String, Object> law = new LinkedHashMap<>();
                        law.put("parentId", item.path("parentId").asText(""));
                        law.put("lawName", item.path("lawName").asText(""));
                        law.put("articleNo", item.path("articleNo").asText(""));
                        law.put("version", item.path("version").asText(""));
                        law.put("effectiveDate", item.path("effectiveDate").asText(""));
                        law.put("rerankScore", item.path("rerankScore").asDouble(0.0));
                        law.put("fullText", item.path("fullText").asText(""));
                        laws.add(law);
                    }
                }
                if (totalHits == 0 || laws.isEmpty()) {
                    String summary = filterNote.isEmpty() ? "命中 0 条现行有效法条" : ("0 条 · " + filterNote);
                    String reminder = "系统现行法条库返回 0 条命中"
                            + (filterNote.isEmpty() ? "" : "（" + filterNote + "）")
                            + "。严禁凭模型自身记忆背诵、补写、拼凑或推测任何法条全文、条号或处罚幅度！必须直接如实告知民警当前法条库暂未收录该法条，并立即结束作答。";
                    return new ToolResultAnalysis("EMPTY", summary, reminder, List.of());
                }
                String summary = "命中 " + laws.size() + " 条现行法条"
                        + (filterNote.isEmpty() ? "" : " · " + filterNote);
                String reminder = "回答中引用的所有法律名称、条号与原文必须严格来自上方检索结果；若结果中不包含民警明确询问的目标法典或目标条号，必须如实说明暂未收录，严禁补充未出现在结果中的其他条号。";
                return new ToolResultAnalysis("OK", summary, reminder, laws);
            }

            // 分工具语义解析：审讯笔录检索（区分命中、ABAC 静默范围过滤 0 命中与常规 0 命中）
            if ("searchCaseNotes".equals(shortName)) {
                int count = root.path("notes").isArray() ? root.path("notes").size() : root.path("totalHits").asInt(0);
                String caseName = root.path("caseName").asText("").trim();
                String scopeNote = root.path("scopeNote").asText("").trim();
                if (count > 0) {
                    String summary = "命中 " + count + " 条笔录原话" + (caseName.isEmpty() ? "" : "（" + caseName + "）");
                    String reminder = "请严格依据上方笔录原话、文书编号、行号与被讯问人姓名作答，严禁篡改或编造未出现的原话、金额、时间或说话人。";
                    return new ToolResultAnalysis("OK", summary, reminder, List.of());
                }
                if (!scopeNote.isEmpty()) {
                    // 自由关键词在 ABAC 权限内静默过滤后 0 命中，提醒模型不得猜测其他单位是否存在该案
                    String summary = "当前权限范围内未命中笔录 (0 条)";
                    String reminder = "本次自由关键词检索已按当前民警 ABAC 权限范围静默过滤且返回 0 条。请如实告知民警在当前权限范围内未查到相关笔录（严禁臆测或暗示其他单位是否存在该案）；如需定向核查具体案件，请提示民警提供准确案件编号（如 C001）。";
                    return new ToolResultAnalysis("EMPTY", summary, reminder, List.of());
                }
                String summary = "未检索到匹配笔录原话 (0 条)";
                String reminder = "未检索到相关笔录原话，请如实告知民警未查到对应供述，严禁编造案情或笔录行号。";
                return new ToolResultAnalysis("EMPTY", summary, reminder, List.of());
            }

            // 分工具语义解析：涉案人员关系图谱（区分确凿关系与 suspect_same 疑似同人边）
            if ("queryPersonGraph".equals(shortName)) {
                int count = root.path("relations").isArray() ? root.path("relations").size() : 0;
                String summary = count > 0 ? ("查到 " + count + " 条图谱关系") : "当前权限范围内未查到关联图谱 (0 条)";
                String reminder = "图谱关系须区分确凿关系与 suspect_same（疑似同人，需人工确认），严禁编造未出现的关联实体或证件号。";
                return new ToolResultAnalysis(count > 0 ? "OK" : "EMPTY", summary, reminder, List.of());
            }

            // 分工具语义解析：办案区人员入出区实时状态
            if ("queryPersonZoneStatus".equals(shortName)) {
                int count = root.path("persons").isArray() ? root.path("persons").size() : 0;
                String caseName = root.path("caseName").asText("").trim();
                String summary = count > 0
                        ? ("查到 " + count + " 名涉案人员状态" + (caseName.isEmpty() ? "" : "（" + caseName + "）"))
                        : "已返回办案区状态核查结果";
                String reminder = "请严格依据上方办案区实时状态回答，严禁篡改入出区时间或状态。";
                return new ToolResultAnalysis("OK", summary, reminder, List.of());
            }

            return new ToolResultAnalysis("OK", "工具执行成功", "", List.of());
        } catch (Exception e) {
            // 非 JSON 纯文本工具返回兜底：压缩空白后截取前 100 字符作为展示摘要
            String compact = rawOutput.replaceAll("\\s+", " ").trim();
            String preview = compact.length() > 100 ? compact.substring(0, 100) + "..." : compact;
            return new ToolResultAnalysis("OK", "返回文本：" + preview, "", List.of());
        }
    }

    /**
     * 将 <system-reminder> 紧贴追加到发给下一跳 LLM 的工具结果尾部（仅当前 Turn 生效，不落库记忆、不污染前端 JSON）。
     */
    public static String attachSystemReminder(String rawOutput, String systemReminder) {
        String base = rawOutput == null ? "" : rawOutput;
        if (systemReminder == null || systemReminder.isBlank()) {
            return base;
        }
        return base + "\n<system-reminder>" + systemReminder.trim() + "</system-reminder>";
    }

    /**
     * 历史轮次工具返回微压缩（Micro-compaction，对标 Claude Code microcompact.ts）：
     * 剥离临时 {@code <system-reminder>}，当原始工具 JSON 超过阈值时压缩为结构化摘要存根，
     * 既大幅节省多轮 Token，又保持 OpenAI assistant(tool_calls) -> tool(tool_call_id) 协议 100% 合法。
     */
    public static String compactToolResultForMemory(String toolName,
                                                    String rawOutput,
                                                    ToolResultAnalysis analysis,
                                                    ObjectMapper mapper) {
        String unwrapped = unwrapMcpTextContent(rawOutput, mapper);
        // 剥离可能残留的临时 reminder
        int reminderIdx = unwrapped.indexOf("<system-reminder>");
        if (reminderIdx >= 0) {
            unwrapped = unwrapped.substring(0, reminderIdx).trim();
        }
        if (unwrapped.length() <= MEMORY_COMPACT_THRESHOLD_CHARS) {
            return unwrapped;
        }
        String shortName = shortToolName(toolName);
        Map<String, Object> stub = new LinkedHashMap<>();
        stub.put("archived", true);
        stub.put("tool", shortName);
        stub.put("status", analysis == null ? "OK" : analysis.status());
        stub.put("summary", analysis == null ? "" : analysis.summary());

        try {
            // 按工具类型保留高信息密度的结构化索引字段，压低后续多轮上下文 Token 占用
            JsonNode root = mapper.readTree(unwrapped);
            if ("searchActiveLaws".equals(shortName) && root.has("laws") && root.get("laws").isArray()) {
                // 法条结果仅保留《法名》条号(版本) 目录清单，省去冗长全文
                List<String> lawRefs = new ArrayList<>();
                for (JsonNode item : root.get("laws")) {
                    lawRefs.add("《" + item.path("lawName").asText("") + "》"
                            + item.path("articleNo").asText("")
                            + "(" + item.path("version").asText("") + ")");
                }
                stub.put("laws", lawRefs);
            } else if ("searchCaseNotes".equals(shortName) && root.has("notes") && root.get("notes").isArray()) {
                // 笔录结果保留案件元信息及前 6 条命中片段（每条截断至 60 字）
                if (root.hasNonNull("caseId")) {
                    stub.put("caseId", root.path("caseId").asText(""));
                }
                if (root.hasNonNull("caseName")) {
                    stub.put("caseName", root.path("caseName").asText(""));
                }
                List<String> noteRefs = new ArrayList<>();
                int maxKeep = Math.min(6, root.get("notes").size());
                for (int i = 0; i < maxKeep; i++) {
                    JsonNode n = root.get("notes").get(i);
                    String txt = n.path("plainText").asText("");
                    if (txt.length() > 60) {
                        txt = txt.substring(0, 60) + "...";
                    }
                    noteRefs.add(n.path("documentId").asText("") + "/" + n.path("qaId").asText("")
                            + "(" + n.path("personName").asText("") + "): " + txt);
                }
                stub.put("notesPreview", noteRefs);
            } else {
                // 其他工具保留前 260 字原始预览作为记忆锚点
                stub.put("preview", unwrapped.substring(0, 260) + "...");
            }
            return mapper.writeValueAsString(stub);
        } catch (Exception e) {
            return "{\"archived\":true,\"tool\":\"" + shortName + "\",\"summary\":\""
                    + (analysis == null ? "" : analysis.summary().replace("\"", "'")) + "\"}";
        }
    }
}
