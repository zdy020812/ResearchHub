package com.researchhub.settings;

import org.springframework.boot.actuate.autoconfigure.health.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.actuate.health.*;
import org.springframework.stereotype.Component;

/** 邮件健康检查跟随当前启用项，避免仍依赖已替换的启动邮箱。 */
/**
 * 邮件健康检查适配器。Actuator 查询时检查当前有效发送配置的连接能力；连接成功仅说明认证/连接可用，不等于验证码已经投递到收件箱。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component("mailHealthIndicator")
@ConditionalOnEnabledHealthIndicator("mail")
public class ConfiguredMailHealth implements HealthIndicator {

  private final VerificationMailSender mail;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public ConfiguredMailHealth(VerificationMailSender mail) {
    this.mail = mail;
  }

  /**
   * 执行当前邮件连接健康检查，返回 Actuator 可识别的健康结果。
   */
  @Override
  public Health health() {
    try {
      mail.checkConnection();
      return Health.up().build();
    } catch (Exception e) {
      return Health.down().withDetail("reason", "邮件连接或认证不可用").build();
    }
  }
}
