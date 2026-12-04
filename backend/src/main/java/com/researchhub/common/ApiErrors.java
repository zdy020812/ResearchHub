package com.researchhub.common;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class ApiErrors {
  private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

  private ResponseEntity<?> error(
      int status, String code, String message, HttpServletRequest request) {
    return ResponseEntity.status(status)
        .body(
            Map.of(
                "code",
                code,
                "message",
                message,
                "requestId",
                String.valueOf(request.getAttribute("requestId")),
                "data",
                Map.of()));
  }

  @ExceptionHandler(ApiException.class)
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
    org.springframework.web.multipart.MultipartException.class
  })
  public ResponseEntity<?> bad(Exception e, HttpServletRequest request) {
    return error(400, "BAD_REQUEST", "请求参数无效", request);
  }

  @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
  public ResponseEntity<?> tooLarge(Exception e, HttpServletRequest request) {
    return error(413, "FILE_TOO_LARGE", "文件超过大小限制（头像 5 MB，PDF 20 MB，Markdown 2 MB）", request);
  }

  @ExceptionHandler(org.springframework.dao.DataAccessException.class)
  public ResponseEntity<?> unavailable(Exception e, HttpServletRequest request) {
    log.warn(
        "Storage unavailable requestId={} type={}",
        request.getAttribute("requestId"),
        e.getClass().getSimpleName());
    return error(503, "STORAGE_UNAVAILABLE", "数据服务暂不可用，请稍后再试", request);
  }

  @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
  public ResponseEntity<?> notFound(Exception e, HttpServletRequest request) {
    return error(404, "NOT_FOUND", "接口不存在", request);
  }

  @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
  public ResponseEntity<?> methodNotAllowed(Exception e, HttpServletRequest request) {
    return error(405, "METHOD_NOT_ALLOWED", "请求方法不支持", request);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> unexpected(Exception e, HttpServletRequest request) {
    Throwable cause=e;for(int depth=0;depth<12&&cause.getCause()!=null&&cause.getCause()!=cause;depth++)cause=cause.getCause();
    log.error(
        "Request failed requestId={} type={} cause={}",
        request.getAttribute("requestId"),
        e.getClass().getSimpleName(),cause.getClass().getSimpleName());
    return error(500, "INTERNAL_ERROR", "服务暂不可用，请稍后再试", request);
  }
}
