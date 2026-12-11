package com.lexguard.common.api;

import java.time.Instant;

public record ApiResponse<T>(
        int code,
        String message,
        T data,
        long timestamp
) {
    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(200, "OK", data, Instant.now().toEpochMilli());
    }

    public static ApiResponse<Void> ok() {
        return new ApiResponse<>(200, "OK", null, Instant.now().toEpochMilli());
    }

    public static <T> ApiResponse<T> fail(int code, String message) {
        return new ApiResponse<>(code, message, null, Instant.now().toEpochMilli());
    }
}
