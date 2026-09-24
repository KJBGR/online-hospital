package com.onlinehospital.common;

import org.springframework.http.HttpStatus;

/**
 * 错误码。
 *
 * 每个码自带 HTTP 状态 —— 不让「业务上失败」被包在 HTTP 200 里返回。
 * （这一点是刻意和常见写法反着来的：把 429/403 塞进 200 的响应体，
 * 网关、重试中间件、监控全都看不见，只有前端要写额外判断。）
 */
public enum ErrorCode {

    OK(0, HttpStatus.OK, "ok"),

    BAD_REQUEST(400, HttpStatus.BAD_REQUEST, "请求参数错误"),
    UNAUTHORIZED(401, HttpStatus.UNAUTHORIZED, "请先登录"),
    FORBIDDEN(403, HttpStatus.FORBIDDEN, "权限不足"),
    NOT_FOUND(404, HttpStatus.NOT_FOUND, "资源不存在"),
    METHOD_NOT_ALLOWED(405, HttpStatus.METHOD_NOT_ALLOWED, "请求方法不支持"),
    CONFLICT(409, HttpStatus.CONFLICT, "资源冲突"),
    RATE_LIMITED(429, HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试"),
    INTERNAL(500, HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误"),
    SERVICE_UNAVAILABLE(503, HttpStatus.SERVICE_UNAVAILABLE, "依赖服务不可用"),

    // 业务码从 1000 起，与 HTTP 状态码分段
    SLOT_SOLD_OUT(1001, HttpStatus.CONFLICT, "号源已约满"),
    SCHEDULE_CLOSED(1002, HttpStatus.CONFLICT, "该号源已停诊"),
    DUPLICATE_APPOINTMENT(1003, HttpStatus.CONFLICT, "请勿重复预约"),
    APPOINTMENT_EXPIRED(1004, HttpStatus.CONFLICT, "预约已超时失效"),
    ILLEGAL_STATE_TRANSITION(1005, HttpStatus.CONFLICT, "当前状态不允许该操作"),
    CONCURRENT_MODIFICATION(1006, HttpStatus.CONFLICT, "数据已被他人修改，请重试"),
    PRESCRIPTION_NOT_REVIEWED(1007, HttpStatus.CONFLICT, "处方尚未通过审核"),
    REVIEW_DIMENSION_FAILED(1008, HttpStatus.SERVICE_UNAVAILABLE, "审方维度执行失败"),
    OCR_FAILED(1009, HttpStatus.BAD_GATEWAY, "处方图片识别失败"),
    LLM_UNAVAILABLE(1010, HttpStatus.SERVICE_UNAVAILABLE, "AI 服务不可用");

    private final int code;
    private final HttpStatus httpStatus;
    private final String defaultMessage;

    ErrorCode(int code, HttpStatus httpStatus, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    public int code() {
        return code;
    }

    public HttpStatus httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
