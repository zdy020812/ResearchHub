package com.researchhub.settings;
import org.springframework.boot.actuate.autoconfigure.health.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.actuate.health.*;
import org.springframework.stereotype.Component;

/** 邮件健康检查跟随当前启用项，避免仍依赖已替换的启动邮箱。 */
@Component("mailHealthIndicator") @ConditionalOnEnabledHealthIndicator("mail")
public class ConfiguredMailHealth implements HealthIndicator {
  private final VerificationMailSender mail;
  public ConfiguredMailHealth(VerificationMailSender mail){this.mail=mail;}
  @Override public Health health(){try{mail.checkConnection();return Health.up().build();}catch(Exception e){return Health.down().withDetail("reason","邮件连接或认证不可用").build();}}
}
