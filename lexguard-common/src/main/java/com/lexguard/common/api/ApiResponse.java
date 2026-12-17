package com.lexguard.common.api;

import java.time.Instant;

/**
 * 全平台统一 HTTP 响应封装（四微服务对外接口及跨服务内部契约均遵循此结构）。
 *
 * @param code      业务状态码（200 表示成功；非 200 表示客户端参数错误、鉴权失败或服务端业务异常）
 * @param message   状态描述或面向调用方的可读错误提示
 * @param data      业务数据载荷（失败或无返回内容时为 {@code null}）
 * @param timestamp 服务端构造响应时的 Unix 毫秒时间戳
 * @param <T>       数据载荷类型
 */
public record ApiResponse<T>(
        int code,
        String message,
        T data,
        long timestamp
) {
    /**
     * 构造带业务数据的成功响应（code=200, message="OK"）。
     */
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(200, "OK", data, Instant.now().toEpochMilli());
    }

    /**
     * 构造无载荷的成功响应（适用于写操作、删除或状态确认接口）。
     */
    public static ApiResponse<Void> ok() {
        return new ApiResponse<>(200, "OK", null, Instant.now().toEpochMilli());
    }

    /**
     * 构造失败响应，data 固定为 {@code null}。
     *
     * @param code    错误状态码（如 400 参数校验失败、401 未登录/令牌失效、403 ABAC 越权拦截、500 系统异常）
     * @param message 错误说明
     */
    public static <T> ApiResponse<T> fail(int code, String message) {
        return new ApiResponse<>(code, message, null, Instant.now().toEpochMilli());
    }
}
