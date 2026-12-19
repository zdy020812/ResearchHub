package com.researchhub.common;

/**
 * 可预期的业务异常，携带 HTTP 状态、业务错误码与面向用户的说明。Service 抛出异常后由 ApiErrors 转成统一响应，不需要各接口重复拼错误 JSON。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
public class ApiException extends RuntimeException {

  public final int status;
  public final String code;

  /**
   * 构造器：初始化此对象或限制工具类实例化；这里不是HTTP接口，也不是数据库查询。
   */
  public ApiException(int status, String code, String message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}
