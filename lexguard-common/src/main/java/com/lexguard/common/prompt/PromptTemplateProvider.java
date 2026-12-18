package com.lexguard.common.prompt;

import java.util.Map;

/**
 * 统一 Prompt 模板渲染与版本追踪接口（依赖倒置抽象）。
 * <p>
 * 架构定位：位于 {@code lexguard-common}，供 {@code ai-server} 与 {@code rag-server} 的业务层面向接口编程，
 * 默认实现为 {@link NacosPromptManager}；解耦业务代码与具体配置中心（Nacos / 本地兜底 YAML / 单测 Mock）。
 */
public interface PromptTemplateProvider {

    /**
     * 根据模板标识渲染 Prompt 文本，将模板中的 {@code {{varName}}} 占位符替换为对应变量值。
     *
     * @param key  Prompt 模板唯一键（对应 YAML 中 {@code prompts} 节点下的 key）
     * @param vars 模板占位符变量映射表，允许为 {@code null} 或空（此时直接返回原模板）
     * @return 渲染后的完整 Prompt 字符串；若模板键不存在则返回空串
     */
    String render(String key, Map<String, String> vars);

    /**
     * 获取当前内存中已加载的所有 Prompt 模板版本号不可变快照（key -> version）。
     * 用于审计日志记录与前端/运维观测当前集群生效的 Prompt 版本。
     *
     * @return 不可变版本号快照 Map
     */
    Map<String, String> snapshotVersions();
}
