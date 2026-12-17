package com.lexguard.ai.infrastructure.config;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.api.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * AI 服务全局 REST 异常处理器。
 * <p>
 * 统一拦截 Controller 与下层服务抛出的业务异常、路由 404 及未捕获系统异常，
 * 封装为标准 {@link ApiResponse} JSON 结构返回给前端，避免泄露原始堆栈页面。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 拦截可预期的领域/业务异常，原样透传业务错误码与中文提示 */
    @ExceptionHandler(BizException.class)
    public ApiResponse<Void> handleBiz(BizException e) {
        return ApiResponse.fail(e.getCode(), e.getMessage());
    }

    /** 拦截无效路径/静态资源缺失异常，返回标准 HTTP 404 而非误报 500 */
    @ExceptionHandler(NoResourceFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> handleNotFound(NoResourceFoundException e) {
        return ApiResponse.fail(404, "资源不存在: " + e.getResourcePath());
    }

    /** 兜底拦截未处理运行时异常，打印完整错误堆栈并向调用方返回 500 摘要 */
    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> handleOther(Exception e) {
        log.error("AiServer unhandled exception", e);
        return ApiResponse.fail(500, "AI 服务内部异常: " + e.getMessage());
    }
}
