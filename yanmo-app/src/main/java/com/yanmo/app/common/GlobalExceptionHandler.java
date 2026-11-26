package com.yanmo.app.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

/**
 * 全局异常处理器：把“各种异常”收敛成“两种形状”。
 *
 * <p>设计要点：</p>
 * <ol>
 *   <li><b>可预期错误</b>（{@link ApiException}）：按枚举映射状态码，文案原样返回；</li>
 *   <li><b>参数错误</b>：统一 422 VALIDATION_FAILED，并把字段名放进 message，
 *       前端可直接标红对应输入框；</li>
 *   <li><b>未知错误</b>：一律 500 INTERNAL，日志记完整堆栈 + traceId，
 *       响应体绝不出现异常类名、SQL、文件路径（防信息泄露）。</li>
 * </ol>
 *
 * <p>注意：本类只覆盖 DispatcherServlet 内部的异常。
 * 过滤器（JWT/内部令牌）里的错误由 {@link ErrorWriter} 直接写响应。</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorEnvelope> handleApi(ApiException ex) {
        // 业务异常不是“事故”，用 warn 级别即可；堆栈只在 debug 需要时打
        log.warn("api_error code={} message={}", ex.code(), ex.getMessage());
        return ResponseEntity.status(ex.code().status())
                .body(ErrorEnvelope.of(ex.code(), ex.getMessage()));
    }

    /** {@code @Valid @RequestBody} 校验失败。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorEnvelope> handleBodyValidation(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(this::describe)
                .collect(Collectors.joining("; "));
        return validation(detail);
    }

    /** 方法参数（@RequestParam / @PathVariable）上的约束校验失败。 */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorEnvelope> handleParamValidation(HandlerMethodValidationException ex) {
        String detail = ex.getAllErrors().stream()
                .map(e -> e.getDefaultMessage() == null ? "参数不合法" : e.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return validation(detail);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorEnvelope> handleMissingParam(MissingServletRequestParameterException ex) {
        return validation("缺少必填参数：" + ex.getParameterName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorEnvelope> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        return validation("参数 " + ex.getName() + " 类型不正确");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorEnvelope> handleUnreadable(HttpMessageNotReadableException ex) {
        return validation("请求体不是合法的 JSON");
    }

    /**
     * 静态资源兜底找不到时，Spring 会抛 {@link NoResourceFoundException}。
     *
     * <p>为什么必须单独处理：Spring 6 对所有未匹配的 GET 请求都会落到静态资源处理器，
     * 找不到就抛这个异常。如果不拦，它会掉进下面的 {@code handleUnknown}，
     * 于是「访问一个不存在的路径」变成 **500 内部错误**——既污染监控，
     * 又让绞杀期「未迁移页」看起来像服务器崩了。正确语义是 404。</p>
     *
     * <p>典型受益者：{@code /favicon.ico}（浏览器每次都请求）与尚未迁移的
     * {@code /search}、{@code /tracker}、{@code /drill}、{@code /plan}、{@code /admin}。</p>
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorEnvelope> handleNoResource(NoResourceFoundException ex) {
        // debug 级别足够：404 是正常流量，不该刷 warn/error
        log.debug("no_resource path={}", ex.getResourcePath());
        return ResponseEntity.status(ErrorCode.NOT_FOUND.status())
                .body(ErrorEnvelope.of(ErrorCode.NOT_FOUND, "路径不存在"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorEnvelope> handleUnknown(Exception ex) {
        // 这里一定要 log.error 带堆栈：用户只拿到 traceId，开发者靠它去日志里找现场
        log.error("unhandled_exception traceId={}", TraceContext.get(), ex);
        return ResponseEntity.status(ErrorCode.INTERNAL.status())
                .body(ErrorEnvelope.of(ErrorCode.INTERNAL));
    }

    private ResponseEntity<ErrorEnvelope> validation(String detail) {
        String message = (detail == null || detail.isBlank()) ? ErrorCode.VALIDATION_FAILED.defaultMessage() : detail;
        return ResponseEntity.status(ErrorCode.VALIDATION_FAILED.status())
                .body(ErrorEnvelope.of(ErrorCode.VALIDATION_FAILED, message));
    }

    private String describe(FieldError error) {
        return error.getField() + " " + (error.getDefaultMessage() == null ? "不合法" : error.getDefaultMessage());
    }
}
