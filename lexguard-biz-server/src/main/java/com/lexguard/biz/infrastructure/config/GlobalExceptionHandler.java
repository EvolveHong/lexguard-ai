package com.lexguard.biz.infrastructure.config;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.api.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 业务中台全局 REST 异常兜底处理器，统一将后端异常转换为标准 {@link ApiResponse} 结构返回给前端及上游微服务（ai-server / mcp-server）。
 *
 * <p>异常映射约定：
 * <ul>
 *   <li>{@link BizException}：已知业务异常（如 404 审讯记录不存在、三标识缺失），透传业务自定义错误码与提示；</li>
 *   <li>{@link SecurityException}：JWT 缺失或无效导致涉密查询被拒绝，映射为 HTTP 401 及错误码 401；</li>
 *   <li>{@link Exception}：未捕获的系统/存储层兜底异常，打印完整错误堆栈并返回错误码 500。</li>
 * </ul>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 处理业务主动抛出的可预期异常，直接返回业务错误码与中文说明。
     */
    @ExceptionHandler(BizException.class)
    public ApiResponse<Void> handleBiz(BizException e) {
        return ApiResponse.fail(e.getCode(), e.getMessage());
    }

    /**
     * 处理涉密接口缺少有效民警 JWT 凭证抛出的安全异常，返回 HTTP 401 Unauthorized。
     */
    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ApiResponse<Void> handleSecurity(SecurityException e) {
        return ApiResponse.fail(401, e.getMessage());
    }

    /**
     * 兜底拦截未预期的系统运行期异常，记录完整堆栈并封装为 500 响应。
     */
    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> handleOther(Exception e) {
        log.error("BizServer unhandled error", e);
        return ApiResponse.fail(500, "业务服务内部异常: " + e.getMessage());
    }
}
