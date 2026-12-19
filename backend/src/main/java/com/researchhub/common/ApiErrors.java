package com.researchhub.common;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * 统一异常处理出口。把校验失败、业务异常、上传超限和基础设施异常等转换成一致的 HTTP 响应；requestId 帮助把页面错误与服务器日志对应起来。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestControllerAdvice
public class ApiErrors {

  private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

  /**
   * 组装统一错误响应，将请求标识与业务错误一起返回。
   */
  private ResponseEntity<?> error(
    int status,
    String code,
    String message,
    HttpServletRequest request
  ) {
    return ResponseEntity.status(status).body(
      Map.of(
        "code",
        code,
        "message",
        message,
        "requestId",
        String.valueOf(request.getAttribute("requestId")),
        "data",
        Map.of()
      )
    );
  }

  @ExceptionHandler(ApiException.class)
  /**
   * 把 ApiException 的业务状态码与说明转换为响应。
   */
  public ResponseEntity<?> api(ApiException e, HttpServletRequest request) {
    return error(e.status, e.code, e.getMessage(), request);
  }

  @ExceptionHandler({
    org.springframework.web.bind.MethodArgumentNotValidException.class,
    org.springframework.http.converter.HttpMessageNotReadableException.class,
    org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
    org.springframework.web.method.annotation.HandlerMethodValidationException.class,
    jakarta.validation.ConstraintViolationException.class,
    org.springframework.web.multipart.support.MissingServletRequestPartException.class,
    org.springframework.web.multipart.MultipartException.class,
  })
  /**
   * 构造参数错误，交给统一异常处理器转换为 HTTP 响应。
   */
  public ResponseEntity<?> bad(Exception e, HttpServletRequest request) {
    return error(400, "BAD_REQUEST", "请求参数无效", request);
  }

  @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
  /**
   * 把上传超出容器限制的异常转换成可读的大小错误。
   */
  public ResponseEntity<?> tooLarge(Exception e, HttpServletRequest request) {
    return error(
      413,
      "FILE_TOO_LARGE",
      "文件超过大小限制（头像 5 MB，PDF 20 MB，Markdown 2 MB）",
      request
    );
  }

  @ExceptionHandler(org.springframework.dao.DataAccessException.class)
  /**
   * 构造临时不可用错误，使调用方可以保留输入后重试。
   */
  public ResponseEntity<?> unavailable(Exception e, HttpServletRequest request) {
    log.warn(
      "Storage unavailable requestId={} type={}",
      request.getAttribute("requestId"),
      e.getClass().getSimpleName()
    );
    return error(503, "STORAGE_UNAVAILABLE", "数据服务暂不可用，请稍后再试", request);
  }

  @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
  /**
   * 把不存在的资源路径转换成统一404响应。
   */
  public ResponseEntity<?> notFound(Exception e, HttpServletRequest request) {
    return error(404, "NOT_FOUND", "接口不存在", request);
  }

  @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
  /**
   * 把不支持的 HTTP 方法转换成明确的错误响应。
   */
  public ResponseEntity<?> methodNotAllowed(Exception e, HttpServletRequest request) {
    return error(405, "METHOD_NOT_ALLOWED", "请求方法不支持", request);
  }

  @ExceptionHandler(Exception.class)
  /**
   * 处理未预期异常，记录诊断信息并返回受控错误。
   */
  public ResponseEntity<?> unexpected(Exception e, HttpServletRequest request) {
    Throwable cause = e;
    for (
      int depth = 0;
      depth < 12 && cause.getCause() != null && cause.getCause() != cause;
      depth++
    ) cause = cause.getCause();
    log.error(
      "Request failed requestId={} type={} cause={}",
      request.getAttribute("requestId"),
      e.getClass().getSimpleName(),
      cause.getClass().getSimpleName()
    );
    return error(500, "INTERNAL_ERROR", "服务暂不可用，请稍后再试", request);
  }
}
