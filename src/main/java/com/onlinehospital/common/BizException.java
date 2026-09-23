package com.onlinehospital.common;

/**
 * 业务异常。带 ErrorCode 而不是裸 RuntimeException ——
 * 裸异常到了 GlobalExceptionHandler 只能兜成 500，把 403/409 这类
 * 有明确语义的失败全糊成「服务器错误」。
 */
public class BizException extends RuntimeException {

    private final ErrorCode errorCode;

    public BizException(ErrorCode errorCode) {
        super(errorCode.defaultMessage());
        this.errorCode = errorCode;
    }

    public BizException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public BizException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }
}
