package com.lexguard.server.service;

import com.alibaba.cloud.nacos.NacosConfigManager;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.lexguard.server.config.LexGuardServerProperties;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Spring Cloud Alibaba 标准 Nacos Prompt 热更新管理器：
 * - 注入框架托管的 NacosConfigManager（无需手写 NacosFactory 与手动关停）；
 * - 对大段多行 Prompt 模板（lexguard-prompts.yaml）使用独立 ConfigService.addListener + YAML 合法性校验 + 原子内存快照替换，
 *   兼顾标准 Spring Cloud 配置中心集成与防脏配置覆盖（避开 @RefreshScope 代理重建风险）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NacosPromptManager {

    private final LexGuardServerProperties props;
    private final ObjectProvider<NacosConfigManager> nacosConfigManagerProvider;
    private final Map<String, String> promptCache = new ConcurrentHashMap<>();
    private final Map<String, String> versionCache = new ConcurrentHashMap<>();

    @PostConstruct
    public void init() {
        loadFallbackDefaults();
        NacosConfigManager manager = nacosConfigManagerProvider.getIfAvailable();
        if (manager == null) {
            log.warn("NacosConfigManager bean not available, using built-in fallback prompts.");
            return;
        }
        try {
            ConfigService configService = manager.getConfigService();
            String dataId = props.getNacos().getPromptDataId();
            String group = props.getNacos().getGroup();
            String content = configService.getConfig(dataId, group, 5000);
            if (content != null && !content.isBlank()) {
                parseYamlAndRefresh(content);
            }

            configService.addListener(dataId, group, new Listener() {
                @Override
                public Executor getExecutor() {
                    return null;
                }

                @Override
                public void receiveConfigInfo(String configInfo) {
                    if (configInfo != null && !configInfo.isBlank()) {
                        log.info("Received Nacos prompt hot-update for {}@{}", dataId, group);
                        parseYamlAndRefresh(configInfo);
                    }
                }
            });
            log.info("NacosPromptManager attached to managed NacosConfigManager ({}@{}), loaded {} templates.",
                    dataId, group, promptCache.size());
        } catch (Exception e) {
            log.warn("Nacos unavailable on startup, using built-in default prompts: {}", e.getMessage());
        }
    }

    public String render(String key, Map<String, String> vars) {
        String tpl = promptCache.getOrDefault(key, "");
        if (vars == null || vars.isEmpty()) {
            return tpl;
        }
        String result = tpl;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            result = result.replace("{{" + e.getKey() + "}}", e.getValue() == null ? "" : e.getValue());
        }
        return result;
    }

    public Map<String, String> snapshotVersions() {
        return Map.copyOf(versionCache);
    }

    private void parseYamlAndRefresh(String yamlContent) {
        try {
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(yamlContent);
            if (!(loaded instanceof Map<?, ?> root)) {
                log.warn("Rejected invalid Prompt YAML from Nacos (root is not a Map), keeping previous snapshot.");
                return;
            }
            Object promptsObj = root.get("prompts");
            if (!(promptsObj instanceof Map<?, ?> promptsMap)) {
                log.warn("Rejected invalid Prompt YAML from Nacos (missing 'prompts' section), keeping previous snapshot.");
                return;
            }
            for (Map.Entry<?, ?> entry : promptsMap.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (entry.getValue() instanceof Map<?, ?> item) {
                    Object content = item.get("content");
                    Object ver = item.get("version");
                    if (content != null) {
                        promptCache.put(key, String.valueOf(content).trim());
                        versionCache.put(key, ver == null ? "v1.0" : String.valueOf(ver));
                    }
                }
            }
        } catch (Exception e) {
            log.error("Rejected malformed Nacos prompt YAML, keeping previous valid snapshot: {}", e.getMessage());
        }
    }

    private void loadFallbackDefaults() {
        promptCache.put("SYSTEM_SHARED_PREFIX", """
                你是公安法制审讯分析引擎，严格遵守原话记录原则与 JSON Schema 输出规范，绝不编造不存在的供述或法条。
                [案件基础信息] 案件类型：{{caseType}} | 案由：{{caseReason}} | 笔录类型：{{recordType}} | 被讯问/询问人：{{personName}}（{{personRole}}）
                [本份笔录正文]
                {{notePlainLines}}""");
        promptCache.put("W1_TEXT_NORM", """
                [任务] 请结合上下文，一次性完成以下两项文本规范检查（不要改变嫌疑人供述原意）：
                1) 语境错别字（checkType=1）：识别同音/形近/程序用语错误；
                2) 口语规范建议（checkType=2）：识别非规范方言/模糊口语，仅作规范建议供民警审定。
                [本轮 AC 自动机按需命中的语境规范规则]
                {{triggeredContextRules}}
                [输出格式] 严格返回纯 JSON：{"items":[{"qaId":"QA_01","checkType":1,"wrongText":"...","suggestText":"...","reason":"...","quote":"所在原话片段"}]}""");
        promptCache.put("W2_ELEMENT_AND_FACT", """
                [任务] 一次性完成三项结构化抽取：
                1) 对照下方二级要素字典，逐项判定笔录覆盖状态（coverStatus: 0未覆盖 1部分覆盖 2完整覆盖）；
                2) 抽取结构化事实卡 facts（时间/地点/人物/涉案金额/行为经过/工具等维度）；
                3) 抽取人物/地点/机构/物品之间的关系三元组 relations（必须附原话 quote，无 quote 不输出）。
                [二级要素字典]
                {{elementDictJson}}
                [输出格式] 严格返回纯 JSON：{"elements":[{"elementCode":"...","coverStatus":2,"qaId":"...","quote":"..."}],"facts":[{"dim":"...","value":"...","qaId":"...","quote":"..."}],"entities":[{"name":"...","type":"PERSON","role":"...","idNo":""}],"relations":[{"from":"...","to":"...","relType":"LOCATED_AT","confidence":0.95,"qaId":"...","quote":"..."}]}""");
        promptCache.put("W3_LAW_CHECK", """
                [任务] 核查笔录中提及的罪名、法条编号与条文内容是否准确，对照下方现行有效权威法条给出纠正建议。
                [RAG 召回现行权威法条 Top-5]
                {{ragTop5Laws}}
                [输出格式] 严格返回纯 JSON：{"items":[{"qaId":"...","wrongText":"...","suggestText":"...","reason":"...","quote":"...","legalSource":"引用的权威法条原文片段"}]}""");
        promptCache.put("L2_CONFLICT", """
                [任务] 深度比对本份笔录内部前后供述矛盾（subType=L-05 等）以及与同案他方事实卡之间的交叉矛盾（subType=H-01 等），只报告确凿的实质冲突。
                [同案他方笔录事实卡]
                {{sameCaseFactCards}}
                [输出格式] 严格返回纯 JSON：{"conflicts":[{"subType":"L-05","riskLevel":3,"summary":"...","qaIdA":"...","quoteA":"...","docIdB":"...","qaIdB":"...","quoteB":"..."}]}""");
        promptCache.put("L2_SENTENCING", """
                [任务] 基于本案行政案件事实卡与下方现行权威法条，给出案情摘要与初步量裁参考区间；若存在次要要素缺失须在 completeness 中明示。
                [缺失次要要素清单] {{missingElements}}
                [RAG 召回现行权威法条 Top-5]
                {{ragTop5Laws}}
                [输出格式] 严格返回纯 JSON：{"caseSummary":"...","completeness":"...","suggestion":"...","legalSource":"引用的权威法条原文片段"}""");
        promptCache.put("L3_SUGGESTION", """
                [任务] 综合缺失要素、已检出矛盾点与同案他方事实，生成 3~5 条高针对性审讯追问建议（避开历史已提建议）。
                [缺失要素] {{missingElements}}
                [已检出矛盾] {{conflictsJson}}
                [同案他方事实] {{sameCaseFactCards}}
                [历史建议] {{historySuggestions}}
                [输出格式] 严格返回纯 JSON：{"suggestions":[{"targetType":"CONFLICT","question":"...","reason":"..."}]}""");
        promptCache.put("L3_REPORT_CH3_CH7", """
                [任务] 基于全案事实卡、矛盾汇总与量裁摘要，生成分析报告第 3 章（案件脉络梳理）与第 7 章（下一步侦查方向建议）。
                [综合摘要] {{caseSummaryContext}}
                [输出格式] 严格返回纯 JSON：{"chapter3Timeline":"...","chapter7NextSteps":"..."}""");
    }
}
