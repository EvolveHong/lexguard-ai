package com.lexguard.ai.qa;

import com.lexguard.common.security.PoliceContextHolder;
import com.lexguard.common.security.PolicePrincipal;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.NonNull;

/**
 * 【平面二 MCP 工具调用安全装饰器】实现跨线程 JWT 绑定与强制清理。
 * <p>
 * <b>为何需要本装饰器</b>：
 * <ul>
 *     <li>HTTP 请求的民警身份原本存放于 Servlet 线程的 {@link PoliceContextHolder}（ThreadLocal）中；</li>
 *     <li>但 {@link SmartQaService} 会将 MCP 工具异步派发至独立的 {@code dagWorkerExecutor} 工作池并发执行，
 *         工作线程天然无法继承 Servlet 线程的 ThreadLocal；</li>
 *     <li>本类在 {@link #call(String, ToolContext)} 执行前，从 {@link ToolContext} 提取随 Turn 捕获的原始 JWT 与
 *         {@link PolicePrincipal} 临时写入当前工作线程的 {@link PoliceContextHolder}，随后底层
 *         {@code McpSyncHttpClientRequestCustomizer} 即可读取并注入 {@code Authorization: Bearer <jwt>} 发往 {@code mcp-server (8082)}；</li>
 *     <li>执行结束（无论正常返回或异常）均在 {@code finally} 块无条件调用 {@link PoliceContextHolder#clear()}，
 *         彻底杜绝工作线程池复用导致不同民警间的权限串号或越权泄漏。</li>
 * </ul>
 */
public class JwtScopedToolCallback implements ToolCallback {

    /** 存放于 {@link ToolContext} 中的原始 JWT 键名 */
    public static final String CTX_JWT = "jwt";
    /** 存放于 {@link ToolContext} 中的已解析民警主体对象键名 */
    public static final String CTX_PRINCIPAL = "principal";

    /** 被装饰的底层 Spring AI MCP {@link ToolCallback} 实例 */
    private final ToolCallback delegate;

    public JwtScopedToolCallback(ToolCallback delegate) {
        this.delegate = delegate;
    }

    /** 透传底层工具名称、描述与入参 JSON Schema 定义 */
    @Override
    @NonNull
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    /** 透传底层工具元数据 */
    @Override
    @NonNull
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    /** 无上下文兜底调用（直接委托底层回调） */
    @Override
    @NonNull
    public String call(@NonNull String toolInput) {
        return delegate.call(toolInput);
    }

    /**
     * 带上下文的核心调用入口：
     * 1. 从 {@code toolContext} 提取发起提问民警的 {@code jwt} 与 {@code principal}；
     * 2. 绑定至当前执行线程（{@code dagWorkerExecutor}）的 {@link PoliceContextHolder}，供底层 MCP HTTP 拦截器取用；
     * 3. 无论工具调用成功与否，{@code finally} 强制清空 ThreadLocal 防止线程复用污染。
     */
    @Override
    @NonNull
    public String call(@NonNull String toolInput, ToolContext toolContext) {
        String jwt = null;
        PolicePrincipal principal = null;
        if (toolContext != null && toolContext.getContext() != null) {
            Object jwtObj = toolContext.getContext().get(CTX_JWT);
            Object prinObj = toolContext.getContext().get(CTX_PRINCIPAL);
            if (jwtObj != null) {
                jwt = jwtObj.toString();
            }
            if (prinObj instanceof PolicePrincipal p) {
                principal = p;
            }
        }
        try {
            if (jwt != null && !jwt.isBlank()) {
                PoliceContextHolder.set(principal, jwt);
            }
            return delegate.call(toolInput, toolContext);
        } finally {
            PoliceContextHolder.clear();
        }
    }
}
