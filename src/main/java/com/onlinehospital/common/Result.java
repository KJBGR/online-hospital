package com.onlinehospital.common;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 统一响应体。controller 一律返回它，不返回 ResponseEntity ——
 * HTTP 状态由 GlobalExceptionHandler 决定，业务层不操心传输层。
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record Result<T>(int code, String message, T data) {

    public static <T> Result<T> ok(T data) {
        return new Result<>(ErrorCode.OK.code(), ErrorCode.OK.defaultMessage(), data);
    }

    public static Result<Void> ok() {
        return new Result<>(ErrorCode.OK.code(), ErrorCode.OK.defaultMessage(), null);
    }

    public static <T> Result<T> fail(ErrorCode errorCode, String message) {
        return new Result<>(errorCode.code(),
                message == null ? errorCode.defaultMessage() : message,
                null);
    }
}
