package com.researchhub.config;

import org.springframework.boot.*;
import com.researchhub.settings.VerificationMailSender;
import org.springframework.stereotype.Component;

/** 只校验 SMTP 握手与认证，不指定收件人、不发送邮件。 */
@Component
public class MailCheck implements ApplicationRunner {
  private final VerificationMailSender mail;

  public MailCheck(VerificationMailSender mail) {
    this.mail = mail;
  }

  @Override
  public void run(ApplicationArguments args) throws Exception {
    if (args.containsOption("check-mail")) {
      mail.checkConnection();
      System.out.println("SMTP connection and authentication successful (no message sent)");
    }
  }
}
