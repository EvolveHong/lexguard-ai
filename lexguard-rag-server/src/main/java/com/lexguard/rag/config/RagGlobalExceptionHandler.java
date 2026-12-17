package com.lexguard.rag.config;

import com.lexguard.common.api.ApiResponse;
import com.lexguard.common.api.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 法律 RAG 微服务全局 REST 异常兜底处理器。
 * <p>将受控业务异常与未捕获系统异常统一封装为标准 {@link ApiResponse} 返回，避免原始堆栈暴露给前端或调用方。
 */
@Slf4j
@RestControllerAdvice
public class RagGlobalExceptionHandler {

    /**
     * 处理预期内的业务校验异常（如版本冲突、非草稿态编辑、文档不存在等），透传业务错误码与提示信息。
     */
    @ExceptionHandler(BizException.class)
    public ApiResponse<Void> handleBiz(BizException e) {
        return ApiResponse.fail(e.getCode(), e.getMessage());
    }

    /**
     * 兜底处理未预期系统异常，记录完整错误堆栈并返回统一 500 提示。
     */
    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> handleOther(Exception e) {
        log.error("RagServer unhandled error", e);
        return ApiResponse.fail(500, "法规检索服务异常: " + e.getMessage());
    }
}
