package com.onlinehospital.common;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 业务异常。HTTP 状态取自 ErrorCode，响应体仍是 Result ——
     * 两者一致，网关和前端看到的是同一个结论。
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result<Void>> handleBiz(BizException ex, HttpServletRequest request) {
        ErrorCode code = ex.errorCode();
        // 4xx 是调用方的问题，按 warn 记且不打栈；5xx 才打栈
        if (code.httpStatus().is5xxServerError()) {
            log.error("业务异常(5xx) {} {} -> {}", request.getMethod(), request.getRequestURI(), ex.getMessage(), ex);
        } else {
            log.warn("业务异常 {} {} -> {} {}", request.getMethod(), request.getRequestURI(), code.code(), ex.getMessage());
        }
        return ResponseEntity.status(code.httpStatus()).body(Result.fail(code, ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleValidation(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> fieldMessage(e))
                .collect(Collectors.joining("; "));
        return ResponseEntity.status(ErrorCode.BAD_REQUEST.httpStatus())
                .body(Result.fail(ErrorCode.BAD_REQUEST, detail));
    }

    private String fieldMessage(FieldError error) {
        return error.getField() + ": " + error.getDefaultMessage();
    }

    /**
     * 参数类型不匹配：枚举写错（{@code status=BOGUS}）、分页参数传了字母。
     *
     * 不加这一条它会被下面的兜底接成 500 —— 于是一次「值传错了」的调用
     * 在日志和监控里长得跟服务器故障一模一样。这类误报的代价不是那一个请求，
     * 而是真正的 500 被淹在里头。
     *
     * 回显调用方自己传的那个值：它是请求里的东西，不是我们的内部信息。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Result<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException ex,
                                                          HttpServletRequest request) {
        Class<?> required = ex.getRequiredType();
        String detail = "参数 %s 的值 '%s' 无法转换为 %s".formatted(
                ex.getName(), ex.getValue(), required == null ? "所需类型" : required.getSimpleName());
        log.warn("参数类型不匹配 {} {} -> {}", request.getMethod(), request.getRequestURI(), detail);
        return ResponseEntity.status(ErrorCode.BAD_REQUEST.httpStatus())
                .body(Result.fail(ErrorCode.BAD_REQUEST, detail));
    }

    /**
     * 上传体积超限（处方图片是最先撞到这个上限的入口）。
     *
     * 它由 Servlet 容器在进入控制器之前抛出，所以**应用里那层按字节数的校验根本没机会跑**
     * —— 不加这一条，一次「照片拍太大了」会被兜底接成 500，
     * 在日志里和真正的服务器故障长得一模一样。
     *
     * 不回显实际上限：那是配置，不是调用方能改的东西；要说的是「太大了，压一下再传」。
     * 上限值在 {@code spring.servlet.multipart.max-file-size}。
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleUploadTooLarge(MaxUploadSizeExceededException ex,
                                                            HttpServletRequest request) {
        log.warn("上传体积超限 {} {}", request.getMethod(), request.getRequestURI());
        return ResponseEntity.status(ErrorCode.BAD_REQUEST.httpStatus())
                .body(Result.fail(ErrorCode.BAD_REQUEST, "上传文件超过体积上限，请压缩后重试"));
    }

    /**
     * 兜底。走到这里说明是我们没预料到的异常 —— 一律 500，
     * 且对外只说「服务器内部错误」，不把栈信息透给调用方。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnknown(Exception ex, HttpServletRequest request) {
        log.error("未捕获异常 {} {}", request.getMethod(), request.getRequestURI(), ex);
        return ResponseEntity.status(ErrorCode.INTERNAL.httpStatus())
                .body(Result.fail(ErrorCode.INTERNAL, ErrorCode.INTERNAL.defaultMessage()));
    }
}
