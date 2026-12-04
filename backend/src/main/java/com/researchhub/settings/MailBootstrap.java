package com.researchhub.settings;
import com.researchhub.auth.AuthService;
import java.util.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.mail.MailProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component @EnableConfigurationProperties(MailProperties.class)
public class MailBootstrap implements ApplicationRunner {
  private final MailProfiles profiles;private final MailProperties mail;private final boolean enabled;
  public MailBootstrap(MailProfiles profiles,MailProperties mail,@Value("${app.mail-bootstrap-enabled:true}")boolean enabled){this.profiles=profiles;this.mail=mail;this.enabled=enabled;}
  @Override public void run(ApplicationArguments args){
    if(!enabled||mail.getUsername()==null||mail.getPassword()==null||mail.getPassword().isBlank())return;
    String email;try{email=AuthService.normalizeEmail(mail.getUsername());}catch(Exception e){return;}
    var p=mail.getProperties();String security=Boolean.parseBoolean(p.getOrDefault("mail.smtp.ssl.enable","false"))?"SSL":Boolean.parseBoolean(p.getOrDefault("mail.smtp.starttls.enable","false"))?"STARTTLS":"PLAIN";
    if(security.equals("PLAIN"))return;
    String provider=MailProfiles.PRESETS.stream().filter(preset->preset.host().equalsIgnoreCase(mail.getHost())&&preset.domains().stream().anyMatch(domain->email.endsWith("@"+domain))).map(MailProfiles.Preset::provider).findFirst().orElse("CUSTOM");
    profiles.importEnvironment(new SmtpTransportFactory.Settings(mail.getHost(),mail.getPort()==null?465:mail.getPort(),email,security),mail.getPassword(),provider);
  }
}
