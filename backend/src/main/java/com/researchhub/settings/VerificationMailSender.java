package com.researchhub.settings;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.*;
import org.springframework.stereotype.Component;

/** 每次发送固定一份配置快照；切换只影响后续请求，不修改正在发送的 SMTP 对象。 */
@Component
public class VerificationMailSender {
  private final JavaMailSender legacy;private final MailProfiles profiles;private final SmtpTransportFactory transport;
  public VerificationMailSender(JavaMailSender legacy,MailProfiles profiles,SmtpTransportFactory transport){this.legacy=legacy;this.profiles=profiles;this.transport=transport;}
  public void send(SimpleMailMessage message){var delivery=profiles.delivery();if(delivery==null){legacy.send(message);return;}var copy=new SimpleMailMessage(message);copy.setFrom(delivery.settings().email());transport.create(delivery.settings(),delivery.secret()).send(copy);}
  public void checkConnection()throws Exception{var delivery=profiles.delivery();if(delivery==null){((JavaMailSenderImpl)legacy).testConnection();return;}transport.check(delivery.settings(),delivery.secret());}
}
