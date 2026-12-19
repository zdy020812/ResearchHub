package com.researchhub.settings;

import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.*;
import org.springframework.stereotype.Component;

/** 每次发送固定一份配置快照；切换只影响后续请求，不修改正在发送的 SMTP 对象。 */
/**
 * 验证码发送适配器。每次发送读取当前启用邮箱，复制消息并设置实际发件地址；环境配置模式使用原发送器，数据库配置模式动态创建传输对象。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class VerificationMailSender {

  private final JavaMailSender legacy;
  private final MailProfiles profiles;
  private final SmtpTransportFactory transport;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public VerificationMailSender(
    JavaMailSender legacy,
    MailProfiles profiles,
    SmtpTransportFactory transport
  ) {
    this.legacy = legacy;
    this.profiles = profiles;
    this.transport = transport;
  }

  /**
   * 通过当前选中的发件配置发送消息。
   */
  public void send(SimpleMailMessage message) {
    var delivery = profiles.delivery();
    if (delivery == null) {
      legacy.send(message);
      return;
    }
    var copy = new SimpleMailMessage(message);
    copy.setFrom(delivery.settings().email());
    transport.create(delivery.settings(), delivery.secret()).send(copy);
  }

  /**
   * 检查当前实际启用邮箱的连接，不发送验证码。
   */
  public void checkConnection() throws Exception {
    var delivery = profiles.delivery();
    if (delivery == null) {
      ((JavaMailSenderImpl) legacy).testConnection();
      return;
    }
    transport.check(delivery.settings(), delivery.secret());
  }
}
