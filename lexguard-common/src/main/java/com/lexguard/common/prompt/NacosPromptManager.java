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
 * 全平台共享的 Nacos Prompt 热更新管理器（位于 lexguard-common，按需条件装配）：
 * - 启动时先加载 classpath:default-prompts.yaml 作为 Nacos 离线兜底；
 * - 接入框架托管的 NacosConfigManager，在 8081 (ai-server) 与 8084 (rag-server) 共同监听 lexguard-prompts.yaml，
 *   经 YAML 合法性校验后原子替换内存快照，不重启服务即可全集群热更新全部 10 套 Prompt。
 */
@Slf4j
@Service
@ConditionalOnClass(NacosConfigManager.class)
public class NacosPromptManager implements PromptTemplateProvider {

    private final ObjectProvider<NacosConfigManager> nacosConfigManagerProvider;
    private final String promptDataId;
    private final String nacosGroup;
    private final Map<String, String> promptCache = new ConcurrentHashMap<>();
    private final Map<String, String> versionCache = new ConcurrentHashMap<>();

    public NacosPromptManager(
            ObjectProvider<NacosConfigManager> nacosConfigManagerProvider,
            @Value("${lexguard.nacos.prompt-data-id:lexguard-prompts.yaml}") String promptDataId,
            @Value("${lexguard.nacos.group:LEXGUARD_GROUP}") String nacosGroup) {
        this.nacosConfigManagerProvider = nacosConfigManagerProvider;
        this.promptDataId = promptDataId;
        this.nacosGroup = nacosGroup;
    }

    @PostConstruct
    public void init() {
        loadClasspathDefaults();
        NacosConfigManager manager = nacosConfigManagerProvider.getIfAvailable();
        if (manager == null) {
            log.warn("NacosConfigManager bean not available, using classpath default-prompts.yaml ({} templates).",
                    promptCache.size());
            return;
        }
        try {
            ConfigService configService = manager.getConfigService();
            String content = configService.getConfig(promptDataId, nacosGroup, 5000);
            if (content != null && !content.isBlank()) {
                parseYamlAndRefresh(content);
            }

            configService.addListener(promptDataId, nacosGroup, new Listener() {
                @Override
                public Executor getExecutor() {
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
            log.warn("Nacos unavailable on startup, using classpath default-prompts.yaml: {}", e.getMessage());
        }
    }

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

    @Override
    public Map<String, String> snapshotVersions() {
        return Map.copyOf(versionCache);
    }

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

    private void parseYamlAndRefresh(String yamlContent) {
        try {
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(yamlContent);
            if (!(loaded instanceof Map<?, ?> root)) {
                log.warn("Rejected invalid Prompt YAML (root is not a Map), keeping previous snapshot.");
                return;
            }
            Object promptsObj = root.get("prompts");
            if (!(promptsObj instanceof Map<?, ?> promptsMap)) {
                log.warn("Rejected invalid Prompt YAML (missing 'prompts' section), keeping previous snapshot.");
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
            log.error("Rejected malformed Prompt YAML, keeping previous valid snapshot: {}", e.getMessage());
        }
    }
}
