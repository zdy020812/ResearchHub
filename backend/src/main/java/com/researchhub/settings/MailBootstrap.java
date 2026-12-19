package com.researchhub.settings;

import com.researchhub.auth.AuthService;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.mail.MailProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 旧环境邮箱配置的启动迁移。读取现有邮件参数，按开关导入加密配置，避免手工重新填写。导入逻辑应幂等，启动不应持续覆盖管理员后续选择。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
@EnableConfigurationProperties(MailProperties.class)
public class MailBootstrap implements ApplicationRunner {

  private final MailProfiles profiles;
  private final MailProperties mail;
  private final boolean enabled;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public MailBootstrap(
    MailProfiles profiles,
    MailProperties mail,
    @Value("${app.mail-bootstrap-enabled:true}") boolean enabled
  ) {
    this.profiles = profiles;
    this.mail = mail;
    this.enabled = enabled;
  }

  /**
   * 执行启动或命令行入口；先看参数/配置开关，再看是否进入初始化分支。
   */
  @Override
  public void run(ApplicationArguments args) {
    if (
      !enabled ||
      mail.getUsername() == null ||
      mail.getPassword() == null ||
      mail.getPassword().isBlank()
    ) return;
    String email;
    try {
      email = AuthService.normalizeEmail(mail.getUsername());
    } catch (Exception e) {
      return;
    }
    var p = mail.getProperties();
    String security = Boolean.parseBoolean(p.getOrDefault("mail.smtp.ssl.enable", "false"))
      ? "SSL"
      : Boolean.parseBoolean(p.getOrDefault("mail.smtp.starttls.enable", "false"))
        ? "STARTTLS"
        : "PLAIN";
    if (security.equals("PLAIN")) return;
    String provider = MailProfiles.PRESETS.stream()
      .filter(
        preset ->
          preset.host().equalsIgnoreCase(mail.getHost()) &&
          preset
            .domains()
            .stream()
            .anyMatch(domain -> email.endsWith("@" + domain))
      )
      .map(MailProfiles.Preset::provider)
      .findFirst()
      .orElse("CUSTOM");
    profiles.importEnvironment(
      new SmtpTransportFactory.Settings(
        mail.getHost(),
        mail.getPort() == null ? 465 : mail.getPort(),
        email,
        security
      ),
      mail.getPassword(),
      provider
    );
  }
}
