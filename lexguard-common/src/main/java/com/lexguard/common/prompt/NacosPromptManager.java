package com.lexguard.common.prompt;

import com.alibaba.cloud.nacos.NacosConfigManager;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 全平台共享的 Nacos Prompt 热更新管理器（位于 {@code lexguard-common}，按需条件装配）。
 * <p>
 * 架构定位与核心设计不变式：
 * <ul>
 *   <li><b>按需装配</b>：通过 {@code @ConditionalOnClass(NacosConfigManager.class)} 确保仅在引入 Nacos 依赖的服务
 *       （{@code ai-server}、{@code rag-server}）中注册，不对无 Nacos 依赖的服务（如纯薄 MCP 网关 {@code mcp-server}）造成启动污染；</li>
 *   <li><b>离线兜底优先</b>：启动时先加载内置 {@code classpath:default-prompts.yaml} 填充内存快照，即便 Nacos 不可用也能保障核心推理链路正常运转；</li>
 *   <li><b>动态热更新与防破坏校验</b>：挂载 Spring Cloud Alibaba 托管的 {@link NacosConfigManager}，监听 {@code lexguard-prompts.yaml}，
 *       推送变更时先做 YAML 结构校验，格式非法则拒绝生效并保留上一版可用快照，避免一次误配置拖垮全集群大模型调用。</li>
 * </ul>
 */
@Slf4j
@Service
@ConditionalOnClass(NacosConfigManager.class)
public class NacosPromptManager implements PromptTemplateProvider {

    /** 延迟获取 NacosConfigManager，允许在 Nacos 被禁用（如单测/离线启动）时优雅降级 */
    private final ObjectProvider<NacosConfigManager> nacosConfigManagerProvider;
    /** Nacos 中托管 Prompt 集合的 DataId（默认 lexguard-prompts.yaml） */
    private final String promptDataId;
    /** Nacos 配置分组（默认 LEXGUARD_GROUP） */
    private final String nacosGroup;
    /** 线程安全的 Prompt 正文快照（templateKey -> 裁剪首尾空白后的模板正文） */
    private final Map<String, String> promptCache = new ConcurrentHashMap<>();
    /** 线程安全的 Prompt 版本号快照（templateKey -> version，供审计留痕与版本核对） */
    private final Map<String, String> versionCache = new ConcurrentHashMap<>();

    public NacosPromptManager(
            ObjectProvider<NacosConfigManager> nacosConfigManagerProvider,
            @Value("${lexguard.nacos.prompt-data-id:lexguard-prompts.yaml}") String promptDataId,
            @Value("${lexguard.nacos.group:LEXGUARD_GROUP}") String nacosGroup) {
        this.nacosConfigManagerProvider = nacosConfigManagerProvider;
        this.promptDataId = promptDataId;
        this.nacosGroup = nacosGroup;
    }

    /**
     * Bean 初始化钩子：完成“内置兜底加载 -> 拉取 Nacos 远端最新配置 -> 注册长轮询热更新监听器”三步初始化。
     */
    @PostConstruct
    public void init() {
        // 1. 先加载 classpath 内置 default-prompts.yaml，确保 Nacos 离线或超时时仍有完整默认模板
        loadClasspathDefaults();
        NacosConfigManager manager = nacosConfigManagerProvider.getIfAvailable();
        if (manager == null) {
            log.warn("NacosConfigManager bean not available, using classpath default-prompts.yaml ({} templates).",
                    promptCache.size());
            return;
        }
        try {
            ConfigService configService = manager.getConfigService();
            // 2. 启动期主动拉取一次远端 Nacos 配置（5 秒超时），用线上最新版本覆盖内置默认值
            String content = configService.getConfig(promptDataId, nacosGroup, 5000);
            if (content != null && !content.isBlank()) {
                parseYamlAndRefresh(content);
            }

            // 3. 注册 Nacos 动态监听器，后续运营/研发修改 Prompt 时不重启服务即可集群热生效
            configService.addListener(promptDataId, nacosGroup, new Listener() {
                @Override
                public Executor getExecutor() {
                    // 返回 null 表示直接复用 Nacos 客户端内部回调线程执行轻量的 YAML 解析与内存刷新
                    return null;
                }

                @Override
                public void receiveConfigInfo(String configInfo) {
                    if (configInfo != null && !configInfo.isBlank()) {
                        log.info("Received Nacos prompt hot-update for {}@{}", promptDataId, nacosGroup);
                        parseYamlAndRefresh(configInfo);
                    }
                }
            });
            log.info("NacosPromptManager attached to managed NacosConfigManager ({}@{}), loaded {} templates.",
                    promptDataId, nacosGroup, promptCache.size());
        } catch (Exception e) {
            // Nacos 建连异常时吞掉异常并降级使用第 1 步已加载的本地兜底快照，不阻塞微服务启动
            log.warn("Nacos unavailable on startup, using classpath default-prompts.yaml: {}", e.getMessage());
        }
    }

    /**
     * 按模板键获取正文并执行 {@code {{key}}} 占位符替换。
     * <p>
     * 说明：使用简单字面量 {@link String#replace} 而非正则替换，避免业务变量（如笔录原文）中的 {@code $} 或 {@code \}
     * 触发正则反向引用异常。
     */
    @Override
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

    /**
     * 返回当前全部已加载 Prompt 的版本号只读副本，避免调用方修改内部缓存。
     */
    @Override
    public Map<String, String> snapshotVersions() {
        return Map.copyOf(versionCache);
    }

    /**
     * 读取类路径下的 {@code default-prompts.yaml} 作为启动基线与离线容灾兜底。
     */
    private void loadClasspathDefaults() {
        ClassPathResource resource = new ClassPathResource("default-prompts.yaml");
        if (!resource.exists()) {
            log.warn("Classpath default-prompts.yaml not found.");
            return;
        }
        try (InputStream in = resource.getInputStream()) {
            String yamlText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            parseYamlAndRefresh(yamlText);
        } catch (Exception e) {
            log.error("Failed to load classpath default-prompts.yaml: {}", e.getMessage());
        }
    }

    /**
     * 解析 Prompt YAML 文本并刷新内存快照。
     * <p>
     * 期望 YAML 结构：
     * <pre>
     * prompts:
     *   inquest_audit:
     *     version: "v1.2"
     *     content: "..."
     * </pre>
     * 防呆机制：若根节点非 Map、缺少 {@code prompts} 节点或 YAML 语法解析异常，均直接拒绝本次推送，
     * 保留 {@link #promptCache} 与 {@link #versionCache} 中的上一版合法快照。
     */
    private void parseYamlAndRefresh(String yamlContent) {
        try {
            // 1. 每次解析创建独立 SnakeYAML 实例（SnakeYAML 非线程安全，不可作为成员变量共享）
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(yamlContent);
            // 2. 校验根节点与 prompts 主节点结构合法性，防止误推送空白或非预期 YAML 破坏线上快照
            if (!(loaded instanceof Map<?, ?> root)) {
                log.warn("Rejected invalid Prompt YAML (root is not a Map), keeping previous snapshot.");
                return;
            }
            Object promptsObj = root.get("prompts");
            if (!(promptsObj instanceof Map<?, ?> promptsMap)) {
                log.warn("Rejected invalid Prompt YAML (missing 'prompts' section), keeping previous snapshot.");
                return;
            }
            // 3. 逐条更新有效模板正文与版本号（未显式声明 version 时默认记为 v1.0）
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
            log.error("Rejected malformed Prompt YAML, keeping previous valid snapshot: {}", e.getMessage());
        }
    }
}
