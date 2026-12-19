package com.researchhub.settings;

import com.researchhub.common.ApiException;
import java.net.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

/**
 * SMTP 连接构建与地址校验。根据主机、端口、SSL/TLS 或 STARTTLS 配置 JavaMailSenderImpl；连接检查与实际发送分开，外部地址限制避免把配置当作访问内网的任意通道。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class SmtpTransportFactory {

  public record Settings(String host, int port, String email, String security) {}

  private final boolean testLocal;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public SmtpTransportFactory(@Value("${app.mail-test-local:false}") boolean testLocal) {
    this.testLocal = testLocal;
  }

  /**
   * 检查输入字段与业务边界，失败时抛出可展示的业务错误。
   */
  public void validate(Settings settings) {
    String host = settings.host();
    if (
      host == null ||
      host.length() > 253 ||
      !host.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?") ||
      settings.port() < 1 ||
      settings.port() > 65535
    ) throw bad();
    if (
      testLocal &&
      Set.of("127.0.0.1", "localhost").contains(host) &&
      Set.of("SSL", "STARTTLS", "PLAIN").contains(settings.security())
    ) return;
    if (!Set.of("SSL", "STARTTLS").contains(settings.security())) throw bad();
    try {
      for (InetAddress ip : InetAddress.getAllByName(host)) if (!publicAddress(ip)) throw bad();
    } catch (ApiException e) {
      throw e;
    } catch (Exception e) {
      throw new ApiException(400, "MAIL_HOST_UNAVAILABLE", "SMTP 地址无法解析，请检查配置");
    }
  }

  /**
   * 检查解析后的地址是否允许作为外部服务端点，过滤本地和内网等受限范围。
   */
  private boolean publicAddress(InetAddress ip) {
    if (
      ip.isAnyLocalAddress() ||
      ip.isLoopbackAddress() ||
      ip.isLinkLocalAddress() ||
      ip.isSiteLocalAddress() ||
      ip.isMulticastAddress()
    ) return false;
    byte[] b = ip.getAddress();
    int first = Byte.toUnsignedInt(b[0]),
      second = Byte.toUnsignedInt(b[1]);
    if (b.length == 16) return (
      (first & 0xe0) == 0x20 &&
      !(
        first == 0x20 &&
        second == 1 &&
        Byte.toUnsignedInt(b[2]) == 0x0d &&
        Byte.toUnsignedInt(b[3]) == 0xb8
      )
    );
    int third = Byte.toUnsignedInt(b[2]);
    return (
      first != 0 &&
      first < 224 &&
      !(first == 100 && second >= 64 && second <= 127) &&
      !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100))) &&
      !(first == 192 && second == 0 && (third == 0 || third == 2)) &&
      !(first == 203 && second == 0 && third == 113)
    );
  }

  /**
   * 构造参数错误，交给统一异常处理器转换为 HTTP 响应。
   */
  private ApiException bad() {
    return new ApiException(
      400,
      "BAD_MAIL_ENDPOINT",
      "请使用公开 SMTP 地址与 SSL/TLS 或 STARTTLS 连接"
    );
  }

  /**
   * 创建当前模块的记录或对象，校验与写入规则见方法体。
   */
  public JavaMailSenderImpl create(Settings settings, String secret) {
    validate(settings);
    var sender = new JavaMailSenderImpl();
    sender.setHost(settings.host());
    sender.setPort(settings.port());
    sender.setUsername(settings.email());
    sender.setPassword(secret);
    sender.setDefaultEncoding("UTF-8");
    Properties p = sender.getJavaMailProperties();
    p.setProperty("mail.smtp.auth", "true");
    p.setProperty("mail.smtp.ssl.enable", Boolean.toString(settings.security().equals("SSL")));
    p.setProperty("mail.smtp.ssl.checkserveridentity", "true");
    p.setProperty(
      "mail.smtp.starttls.enable",
      Boolean.toString(settings.security().equals("STARTTLS"))
    );
    p.setProperty(
      "mail.smtp.starttls.required",
      Boolean.toString(settings.security().equals("STARTTLS"))
    );
    for (String key : List.of("connectiontimeout", "timeout", "writetimeout"))
      p.setProperty("mail.smtp." + key, "5000");
    p.setProperty("mail.debug", "false");
    return sender;
  }

  /**
   * 检查 SMTP 连接与认证是否通过；调用方据结果决定是否切换配置。
   */
  public void check(Settings settings, String secret) throws Exception {
    create(settings, secret).testConnection();
  }
}
