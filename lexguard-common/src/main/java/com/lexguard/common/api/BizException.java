package com.lexguard.common.api;

import lombok.Getter;

/**
 * 全平台统一业务异常（非受检异常）。
 * <p>
 * 定位与职责：在参数不合法、ABAC 数据权限越权拦截、资源不存在或业务流程规则不满足时抛出，
 * 由各微服务的全局异常处理器统一捕获并封装为 {@link ApiResponse#fail(int, String)} 返回，
 * 避免底层技术异常堆栈直接暴露给前端或上游服务。
 */
@Getter
public class BizException extends RuntimeException {

    /**
     * 业务错误码（通常对齐 HTTP 语义，如 400 请求参数错误、401 令牌无效、403 越权拦截、404 资源不存在、429 触发限流）。
     */
    private final int code;

    /**
     * 使用自定义错误码与错误描述构造业务异常。
     *
     * @param code    业务错误码
     * @param message 可读错误提示
     */
    public BizException(int code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * 使用默认错误码 400（参数/业务校验失败）构造业务异常。
     *
     * @param message 可读错误提示
     */
    public BizException(String message) {
        this(400, message);
    }
}
