package com.researchhub.config;

import com.researchhub.settings.VerificationMailSender;
import org.springframework.boot.*;
import org.springframework.stereotype.Component;

/** 只校验 SMTP 握手与认证，不指定收件人、不发送邮件。 */
/**
 * 命令行邮件连接检查入口。通过启动参数触发诊断，把连接能力与普通 Web 请求分开；详细操作见 run，勿将连接检查误读为向用户发送验证码。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class MailCheck implements ApplicationRunner {

  private final VerificationMailSender mail;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public MailCheck(VerificationMailSender mail) {
    this.mail = mail;
  }

  /**
   * 执行启动或命令行入口；先看参数/配置开关，再看是否进入初始化分支。
   */
  @Override
  public void run(ApplicationArguments args) throws Exception {
    if (args.containsOption("check-mail")) {
      mail.checkConnection();
      System.out.println("SMTP connection and authentication successful (no message sent)");
    }
  }
}
