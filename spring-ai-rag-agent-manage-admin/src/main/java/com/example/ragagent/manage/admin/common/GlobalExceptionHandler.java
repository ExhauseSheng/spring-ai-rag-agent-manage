package com.example.ragagent.manage.admin.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
// Spring Framework 7 起该类位于 support 子包（M2-003：与 6.x 的 org.springframework.web.multipart 不同）
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
// 注意：报告日志写作 org.springframework.multipart（转录丢 .web），字节码实证为 web 子包
import org.springframework.web.multipart.MultipartException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result<Void>> handleBiz(BizException e) {
        return ResponseEntity.status(e.getStatus()).body(Result.error(e.getStatus(), e.getMessage()));
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Result<Void>> handleAuth(AuthenticationException e) {
        return ResponseEntity.status(401).body(Result.error(401, "用户名或密码错误"));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Result<Void>> handleAccessDenied(AccessDeniedException e) {
        return ResponseEntity.status(403).body(Result.error(403, "无权限"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleValidation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(err -> err.getDefaultMessage() == null ? "参数校验失败" : err.getDefaultMessage())
                .orElse("参数校验失败");
        return ResponseEntity.badRequest().body(Result.error(400, message));
    }

    /**
     * 请求体不是合法 JSON / 反序列化失败（D2）→ 400。
     * 这类错误是调用方写错了请求，不落 {@link Exception} 兜底的 500"系统错误"。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Result<Void>> handleNotReadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(Result.error(400, "请求体格式错误（不是合法 JSON）"));
    }

    /** 路径变量/查询参数类型不匹配（如 id=abc 而接口要 Long）（D2）→ 400。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Result<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return ResponseEntity.badRequest().body(Result.error(400, "参数类型错误：" + e.getName()));
    }

    /** 缺少必填查询参数（D2）→ 400。 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Result<Void>> handleMissingParameter(MissingServletRequestParameterException e) {
        return ResponseEntity.badRequest().body(Result.error(400, "缺少必填参数：" + e.getParameterName()));
    }

    /**
     * 路径存在但方法不匹配（如只有 PUT/DELETE 的路径收到 GET）→ 405。
     * M2-001 观察项：此类路由匹配异常应返回语义化状态码而非 500"系统错误"。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(405).body(Result.error(405, "请求方式不支持"));
    }

    /** 接口路径不存在（未匹配任何 handler 的资源路径）→ 404，不再落 500。 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Result<Void>> handleNoResource(NoResourceFoundException e) {
        return ResponseEntity.status(404).body(Result.error(404, "接口不存在"));
    }

    /**
     * multipart 单文件超限（服务端硬闸，51MB 等边界直传）→ 400 携带规则文案，
     * 与前端预检同口径（M2测试报告 建议项：更精确状态码而非 500）。
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleMaxUploadSize(MaxUploadSizeExceededException e) {
        return ResponseEntity.badRequest().body(Result.error(400, "单文件不能超过 50MB"));
    }

    /** 上传请求缺 files 部件（如 curl 漏 -F files=@…）→ 400。 */
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<Result<Void>> handleMissingPart(MissingServletRequestPartException e) {
        return ResponseEntity.badRequest().body(Result.error(400, "缺少上传文件"));
    }

    /**
     * 整个请求非 multipart（curl 漏 -F 时 RequestParamMethodArgumentResolver 抛
     * "Current request is not a multipart request"）或其它 multipart 解析失败 → 400
     * （M2-006，原落 500）。
     * MaxUploadSizeExceededException / MissingServletRequestPartException 均为其子类，
     * Spring 按最具体类型选 handler，各自文案不受影响。
     */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Result<Void>> handleMultipart(MultipartException e) {
        return ResponseEntity.badRequest()
                .body(Result.error(400, "缺少上传文件（请使用 multipart/form-data 提交）"));
    }

    /**
     * Redis 故障兜底 → 503（fail-closed）：验证码/限流/黑名单任一 Redis 操作失败时
     * 绝不跳过验证码放行（登录链路已在 Service/Controller 层显式包装，此处为兜底）。
     */
    @ExceptionHandler({RedisConnectionFailureException.class, RedisSystemException.class})
    public ResponseEntity<Result<Void>> handleRedisFailure(Exception e) {
        log.error("Redis unavailable", e);
        return ResponseEntity.status(503).body(Result.error(503, "登录服务暂不可用，请稍后重试"));
    }

    /**
     * 数据完整性冲突 → 500"数据操作失败"（区别于笼统"系统错误"，便于定位）。
     * 唯一键冲突是其子类 DuplicateKeyException，仍由 DuplicateKeyHandler 更具体地
     * 处理为 409（Spring 按最具体异常类型选 handler，互不覆盖）；
     * 其余完整性违约（NOT NULL/FK 等）属服务端缺陷，500 语义正确。
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Result<Void>> handleDataIntegrity(DataIntegrityViolationException e) {
        log.error("Data integrity violation", e);
        return ResponseEntity.internalServerError().body(Result.error(500, "数据操作失败"));
    }

    /**
     * 客户端断开 SSE/异步请求（Tomcat 错误通知）不是服务端故障：降为 DEBUG，
     * 直接返回 void，避免再走消息转换器产生 “No converter for Result … text/event-stream” 二次噪音。
     */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleClientDisconnected(AsyncRequestNotUsableException e) {
        log.debug("客户端已断开（异步响应不可用）：{}", e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnknown(Exception e) {
        log.error("Unhandled exception", e);
        return ResponseEntity.internalServerError().body(Result.error(500, "系统错误"));
    }
}
