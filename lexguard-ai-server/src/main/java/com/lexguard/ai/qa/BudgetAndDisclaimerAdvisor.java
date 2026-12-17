package com.lexguard.ai.qa;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 问答上下文原子预算管控 + 确定性会话级法条引用溯源审计（Citation Grounding Audit）：
 * 1. 上下文预算裁剪严格按「原子单元」进行（AssistantMessage(toolCalls) 与紧随其后的 ToolResponseMessage 不可拆分），
 *    杜绝拆散工具调用对导致大模型网关报 HTTP 400；
 * 2. 彻底摒弃宽泛正则猜测免责声明，改为基于本会话已检索法条集合（sessionVerifiedLawKeys）的确定性法条引用核验，
 *    输出结构化 ComplianceAudit 元数据由前端独立渲染，绝不污染模型正文与多轮对话记忆。
 */
@Component
public class BudgetAndDisclaimerAdvisor implements StreamAdvisor {

    /** 单次发往大模型的 Prompt 字符总预算上限（约合 2~3 万中文 Token，超限时按原子单元淘汰最旧历史） */
    private static final int MAX_PROMPT_CHARS = 48_000;

    /** 提取正文中的显式成文法引用：《法名》第X条（含之X） */
    private static final Pattern STATUTORY_CITATION_PATTERN = Pattern.compile(
            "《([^》]{2,40})》\\s*第([一二三四五六七八九十百千零〇0-9]+条(?:之[一二三四五六七八九十0-9]+)?)"
    );

    /** 提取具体法定刑罚/治安处罚幅度表述（仅匹配真实量刑/罚则条款，绝不误伤“违法/犯罪/盗窃案”等常规办案词汇） */
    private static final Pattern STATUTORY_PENALTY_CLAUSE_PATTERN = Pattern.compile(
            "处[一二三四五六七八九十百千0-9]+(?:日|个月|年)(?:以上|以下)|并处[一二三四五六七八九十百千万0-9]+元(?:以上|以下)罚款|处(?:三年|五年|七年|十年|无期徒刑|死刑|拘役|管制)"
    );

    /**
     * 结构化法条引用合规审计结果（随 {@code turn_done} 事件独立下发前端渲染，绝不拼入正文或会话记忆）。
     *
     * @param level               审计级别：{@code VERIFIED_LAW}（已核验命中）/ {@code LAW_UNINDEXED}（库未收录拒答）/ {@code UNVERIFIED_CITATION}（存在未核验引用或裸判罚则）/ {@code GENERAL}（常规办案问答）
     * @param badge               前端展示的简短徽章文案
     * @param message             详细合规提示语
     * @param unverifiedCitations 检出的未经本会话法条库核验的越界法条展示列表
     */
    public record ComplianceAudit(String level,
                                  String badge,
                                  String message,
                                  List<String> unverifiedCitations) {
        /** 转为有序 Map 供 SSE JSON 载荷序列化 */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("level", level);
            map.put("badge", badge);
            map.put("message", message);
            map.put("unverifiedCitations", unverifiedCitations);
            return map;
        }
    }

    /** 从模型正文中提取的单条成文法引用（原始展示文本 + 归一化唯一键 {@code 法名#条号}） */
    public record StatutoryCitation(String display, String canonicalKey) {
    }

    /** Spring AI 流式 Advisor 入口：在发往模型前对 Prompt 执行原子单元预算裁剪 */
    @Override
    @NonNull
    public Flux<ChatClientResponse> adviseStream(@NonNull ChatClientRequest request, @NonNull StreamAdvisorChain chain) {
        Prompt budgeted = enforceBudget(request.prompt());
        return chain.nextStream(request.mutate().prompt(budgeted).build());
    }

    /**
     * 规范化中国成文法法名（剥离书名号、空白与通用“中华人民共和国”前缀），使《中华人民共和国刑法》与《刑法》统一对齐。
     */
    public static String normalizeLawName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = raw.replace("《", "").replace("》", "").replaceAll("\\s+", "");
        if (cleaned.startsWith("中华人民共和国") && cleaned.length() > 7) {
            cleaned = cleaned.substring(7);
        }
        return cleaned;
    }

    /**
     * 规范化中文/阿拉伯法条编号（如“第二百九十二条”/“第292条”→“292”，“第一百三十三条之一”→“133之1”）。
     */
    public static String normalizeArticleNo(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.replaceAll("\\s+", "");
        if (s.startsWith("第")) {
            s = s.substring(1);
        }
        int zhiIdx = s.indexOf('之');
        String mainPart = zhiIdx >= 0 ? s.substring(0, zhiIdx) : s;
        String suffixPart = zhiIdx >= 0 ? s.substring(zhiIdx + 1) : "";
        mainPart = mainPart.replace("条", "");
        suffixPart = suffixPart.replace("条", "");

        int mainNum = parseChineseOrArabicInt(mainPart);
        if (mainNum <= 0) {
            return s;
        }
        if (!suffixPart.isEmpty()) {
            int subNum = parseChineseOrArabicInt(suffixPart);
            if (subNum > 0) {
                return mainNum + "之" + subNum;
            }
            return mainNum + "之" + suffixPart;
        }
        return String.valueOf(mainNum);
    }

    /**
     * 组合归一化后的法名与条号，生成会话级法条白名单唯一匹配键（如 {@code 刑法#303}、{@code 刑法#133之1}）。
     */
    public static String canonicalLawKey(String lawName, String articleNo) {
        String normLaw = normalizeLawName(lawName);
        String normArt = normalizeArticleNo(articleNo);
        if (normLaw.isEmpty() || normArt.isEmpty()) {
            return "";
        }
        return normLaw + "#" + normArt;
    }

    /**
     * 从模型回答正文中按正则抽取全部显式成文法引用（{@code 《法名》第X条}），并按归一化键去重保持出现顺序。
     */
    public static List<StatutoryCitation> extractStatutoryCitations(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<StatutoryCitation> out = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        Matcher m = STATUTORY_CITATION_PATTERN.matcher(text);
        while (m.find()) {
            String law = m.group(1).trim();
            String art = "第" + m.group(2).trim();
            String key = canonicalLawKey(law, art);
            if (!key.isEmpty() && seenKeys.add(key)) {
                out.add(new StatutoryCitation("《" + law + "》" + art, key));
            }
        }
        return out;
    }

    /**
     * 确定性会话级法条引用溯源审计：
     * - 校验本轮回答中的所有《法名》第X条是否均来源于本会话经 searchActiveLaws 核验返回的真实法条；
     * - 区分“已核验命中(VERIFIED_LAW)”、“已查库未收录拒答(LAW_UNINDEXED)”、“存在未核验法条或裸判处罚幅度(UNVERIFIED_CITATION)”与“常规办案问答(GENERAL)”；
     * - 对纯对话回顾（复述前轮已核验法条）、案件事实查询、ABAC 拦截均零误报。
     */
    public ComplianceAudit auditCompliance(String answerText,
                                           boolean lawToolCalledThisTurn,
                                           List<Map<String, Object>> retrievedLawsThisTurn,
                                           Set<String> sessionVerifiedLawKeys,
                                           boolean sessionEverCalledLawTool) {
        String safeAnswer = answerText == null ? "" : answerText;
        boolean hasHitsThisTurn = retrievedLawsThisTurn != null && !retrievedLawsThisTurn.isEmpty();
        Set<String> verifiedKeys = sessionVerifiedLawKeys == null ? Set.of() : sessionVerifiedLawKeys;

        List<StatutoryCitation> cited = extractStatutoryCitations(safeAnswer);
        List<String> unverified = new ArrayList<>();
        for (StatutoryCitation c : cited) {
            if (!verifiedKeys.contains(c.canonicalKey())) {
                unverified.add(c.display());
            }
        }
        boolean hasPenaltyClause = STATUTORY_PENALTY_CLAUSE_PATTERN.matcher(safeAnswer).find();

        // 1. 本轮调用了法条库但 0 命中（闭卷未收录场景）
        if (lawToolCalledThisTurn && !hasHitsThisTurn) {
            if (hasPenaltyClause) {
                return new ComplianceAudit(
                        "UNVERIFIED_CITATION",
                        "未核验警示",
                        "法条库返回 0 条命中但回答包含具体处罚幅度，请务必以权威法典原文核实，严禁直接作为执法依据。",
                        unverified
                );
            }
            return new ComplianceAudit(
                    "LAW_UNINDEXED",
                    "法条库未收录",
                    "本轮已检索系统现行有效法条库（命中 0 条），未收录条文已按零幻觉红线拒答，请联系法制管理员入库后查询。",
                    List.of()
            );
        }

        // 2. 本轮调用了法条库且命中现行法条
        if (lawToolCalledThisTurn) {
            if (!unverified.isEmpty()) {
                return new ComplianceAudit(
                        "UNVERIFIED_CITATION",
                        "发现未核验引用",
                        "回答中引用了本次未从现行法条库召回的条文（" + String.join("、", unverified) + "），请务必对照权威法典原文核实，不作为法定裁判依据。",
                        unverified
                );
            }
            return new ComplianceAudit(
                    "VERIFIED_LAW",
                    "已核验现行法条库（" + retrievedLawsThisTurn.size() + "条）",
                    "以上分析结合系统检索到的现行有效权威法条辅助生成，仅供办案民警参考，不作为法定裁判依据。",
                    List.of()
            );
        }

        // 3. 本轮未调用法条库：仅在出现本会话从未检索过的法条引用，或全会话零法条核验却输出具体处罚幅度时触发警示
        if (!unverified.isEmpty()) {
            return new ComplianceAudit(
                    "UNVERIFIED_CITATION",
                    "未核验法条引用",
                    "回答提及了本会话未经理据核验的法条（" + String.join("、", unverified) + "），请务必以现行权威法典原文核实，不作为法定裁判依据。",
                    unverified
            );
        }
        if (!sessionEverCalledLawTool && hasPenaltyClause) {
            return new ComplianceAudit(
                    "UNVERIFIED_CITATION",
                    "未核验处罚幅度",
                    "回答涉及具体法定处罚幅度但本会话未触发法条库核验，请以现行权威法典原文为准，不作为法定裁判依据。",
                    List.of()
            );
        }

        // 4. 常规办案查询、ABAC 拒答、或引用了本会话前轮已核验法条的对话回顾 → 静默常规态，零误报
        return new ComplianceAudit(
                "GENERAL",
                "办案辅助",
                "以上内容由 LexGuard AI 基于已授权办案数据与会话上下文辅助生成，仅供办案民警参考。",
                List.of()
        );
    }

    /**
     * 原子单元上下文预算裁剪：
     * - 始终固定 SystemMessage；
     * - 将 AssistantMessage(toolCalls) 与紧随其后的 ToolResponseMessage 打包为不可拆分原子单元；
     * - 超预算时从最旧历史单元开始淘汰，绝不产生孤立 ToolResponseMessage 导致模型网关报 HTTP 400。
     */
    public Prompt enforceBudget(Prompt prompt) {
        return enforceBudget(prompt, MAX_PROMPT_CHARS);
    }

    /** 使用指定字符预算执行原子单元裁剪（公开重载便于单元测试验证精确边界） */
    public Prompt enforceBudget(Prompt prompt, int maxChars) {
        List<Message> msgs = prompt.getInstructions();
        if (msgs.isEmpty()) {
            return prompt;
        }
        int totalChars = msgs.stream().mapToInt(BudgetAndDisclaimerAdvisor::measureMessageChars).sum();
        if (totalChars <= maxChars) {
            return prompt;
        }

        List<Message> systemMsgs = new ArrayList<>();
        List<Message> nonSystemMsgs = new ArrayList<>();
        int used = 0;
        for (Message m : msgs) {
            if (m instanceof SystemMessage) {
                systemMsgs.add(m);
                used += measureMessageChars(m);
            } else {
                nonSystemMsgs.add(m);
            }
        }

        // 将非系统消息分组为原子单元：[AssistantMessage(hasToolCalls) + 紧随的 ToolResponseMessage*] 不可拆分
        List<List<Message>> atomicUnits = new ArrayList<>();
        for (int i = 0; i < nonSystemMsgs.size(); i++) {
            Message curr = nonSystemMsgs.get(i);
            if (curr instanceof AssistantMessage am && am.hasToolCalls()) {
                List<Message> unit = new ArrayList<>();
                unit.add(curr);
                while (i + 1 < nonSystemMsgs.size() && nonSystemMsgs.get(i + 1) instanceof ToolResponseMessage) {
                    unit.add(nonSystemMsgs.get(++i));
                }
                atomicUnits.add(unit);
            } else if (curr instanceof ToolResponseMessage) {
                // 防御性归并：若遇到孤立 ToolResponseMessage，不单独落入上下文
                if (!atomicUnits.isEmpty()) {
                    atomicUnits.getLast().add(curr);
                }
            } else {
                atomicUnits.add(List.of(curr));
            }
        }

        if (atomicUnits.isEmpty()) {
            return new Prompt(systemMsgs, prompt.getOptions());
        }

        // 始终保留最新一个原子单元，再从后往前按预算尽量保留历史原子单元
        List<List<Message>> keptUnits = new ArrayList<>();
        List<Message> latestUnit = atomicUnits.getLast();
        keptUnits.add(latestUnit);
        used += measureUnitChars(latestUnit);

        for (int i = atomicUnits.size() - 2; i >= 0; i--) {
            List<Message> unit = atomicUnits.get(i);
            int unitChars = measureUnitChars(unit);
            if (used + unitChars <= maxChars) {
                keptUnits.addFirst(unit);
                used += unitChars;
            } else {
                break;
            }
        }

        List<Message> finalMsgs = new ArrayList<>(systemMsgs);
        for (List<Message> unit : keptUnits) {
            finalMsgs.addAll(unit);
        }
        return new Prompt(finalMsgs, prompt.getOptions());
    }

    /** 累加单个原子单元内全部消息的估算字符占用 */
    private static int measureUnitChars(List<Message> unit) {
        int sum = 0;
        for (Message m : unit) {
            sum += measureMessageChars(m);
        }
        return sum;
    }

    /**
     * 估算单条消息的实际字符消耗：
     * 除正文 {@code text} 外，额外计入 {@code AssistantMessage.toolCalls} 的工具名/JSON 入参
     * 以及 {@code ToolResponseMessage} 的返回数据，防止大载荷工具响应绕过字符预算统计。
     */
    private static int measureMessageChars(Message m) {
        if (m == null) {
            return 0;
        }
        int len = m.getText() == null ? 0 : m.getText().length();
        if (m instanceof AssistantMessage am && am.hasToolCalls()) {
            for (AssistantMessage.ToolCall tc : am.getToolCalls()) {
                len += tc.name().length() + tc.arguments().length();
            }
        } else if (m instanceof ToolResponseMessage trm) {
            for (ToolResponseMessage.ToolResponse r : trm.getResponses()) {
                len += r.name().length() + r.responseData().length();
            }
        }
        return Math.max(len, 1);
    }

    /**
     * 通用中文/阿拉伯正整数解析器（用于法条编号归一化，覆盖 1~9999 常见成文法条号）。
     * 特别兼容首位省略「一」的中文十位表达（如「第十条」中 {@code unitVal == 0 && mul == 10} 按 {@code 1 * 10} 计算）。
     */
    private static int parseChineseOrArabicInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        String s = raw.trim();
        if (s.chars().allMatch(Character::isDigit)) {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        int total = 0;
        int unitVal = 0;
        boolean seenAny = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int digit = chineseDigit(c);
            if (digit >= 0) {
                unitVal = digit;
                seenAny = true;
            } else {
                int mul = chineseUnit(c);
                if (mul > 0) {
                    // 兼容「第十条」「第十五条」等省略前置「一」的中文习惯写法
                    total += (unitVal == 0 && mul == 10 ? 1 : unitVal) * mul;
                    unitVal = 0;
                    seenAny = true;
                }
            }
        }
        total += unitVal;
        return seenAny ? total : -1;
    }

    /** 单个中文数字字符转阿拉伯数字（兼容简体零/〇、二/两） */
    private static int chineseDigit(char c) {
        return switch (c) {
            case '零', '〇' -> 0;
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }

    /** 中文位权字符（十/百/千）转对应乘数 */
    private static int chineseUnit(char c) {
        return switch (c) {
            case '十' -> 10;
            case '百' -> 100;
            case '千' -> 1000;
            default -> -1;
        };
    }

    @Override
    @NonNull
    public String getName() {
        return "BudgetAndDisclaimerAdvisor";
    }

    @Override
    public int getOrder() {
        return 100;
    }
}
