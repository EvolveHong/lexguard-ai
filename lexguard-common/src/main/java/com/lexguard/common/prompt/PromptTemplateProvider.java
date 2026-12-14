package com.lexguard.common.prompt;

import java.util.Map;

/**
 * 统一 Prompt 模板渲染接口（依赖倒置，供 rag-core / server / mcp-server 面向接口编程）。
 */
public interface PromptTemplateProvider {

    String render(String key, Map<String, String> vars);

    Map<String, String> snapshotVersions();
}
