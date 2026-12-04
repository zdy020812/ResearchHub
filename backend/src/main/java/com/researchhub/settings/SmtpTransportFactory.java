package com.researchhub.settings;

import com.researchhub.common.ApiException;
import java.net.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

@Component
public class SmtpTransportFactory {
  public record Settings(String host,int port,String email,String security) {}
  private final boolean testLocal;
  public SmtpTransportFactory(@Value("${app.mail-test-local:false}")boolean testLocal){this.testLocal=testLocal;}
  public void validate(Settings settings){
    String host=settings.host();
    if(host==null||host.length()>253||!host.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?")||settings.port()<1||settings.port()>65535)throw bad();
    if(testLocal&&Set.of("127.0.0.1","localhost").contains(host)&&Set.of("SSL","STARTTLS","PLAIN").contains(settings.security()))return;
    if(!Set.of("SSL","STARTTLS").contains(settings.security()))throw bad();
    try {for(InetAddress ip:InetAddress.getAllByName(host))if(!publicAddress(ip))throw bad();}
    catch(ApiException e){throw e;}catch(Exception e){throw new ApiException(400,"MAIL_HOST_UNAVAILABLE","SMTP 地址无法解析，请检查配置");}
  }
  private boolean publicAddress(InetAddress ip){
    if(ip.isAnyLocalAddress()||ip.isLoopbackAddress()||ip.isLinkLocalAddress()||ip.isSiteLocalAddress()||ip.isMulticastAddress())return false;
    byte[] b=ip.getAddress();int first=Byte.toUnsignedInt(b[0]),second=Byte.toUnsignedInt(b[1]);
    if(b.length==16)return (first&0xe0)==0x20&&!(first==0x20&&second==1&&Byte.toUnsignedInt(b[2])==0x0d&&Byte.toUnsignedInt(b[3])==0xb8);
    int third=Byte.toUnsignedInt(b[2]);return first!=0&&first<224&&!(first==100&&second>=64&&second<=127)&&!(first==198&&(second==18||second==19||second==51&&third==100))&&!(first==192&&second==0&&(third==0||third==2))&&!(first==203&&second==0&&third==113);
  }
  private ApiException bad(){return new ApiException(400,"BAD_MAIL_ENDPOINT","请使用公开 SMTP 地址与 SSL/TLS 或 STARTTLS 连接");}
  public JavaMailSenderImpl create(Settings settings,String secret){
    validate(settings);var sender=new JavaMailSenderImpl();sender.setHost(settings.host());sender.setPort(settings.port());sender.setUsername(settings.email());sender.setPassword(secret);sender.setDefaultEncoding("UTF-8");
    Properties p=sender.getJavaMailProperties();p.setProperty("mail.smtp.auth","true");p.setProperty("mail.smtp.ssl.enable",Boolean.toString(settings.security().equals("SSL")));p.setProperty("mail.smtp.ssl.checkserveridentity","true");p.setProperty("mail.smtp.starttls.enable",Boolean.toString(settings.security().equals("STARTTLS")));p.setProperty("mail.smtp.starttls.required",Boolean.toString(settings.security().equals("STARTTLS")));
    for(String key:List.of("connectiontimeout","timeout","writetimeout"))p.setProperty("mail.smtp."+key,"5000");
    p.setProperty("mail.debug","false");return sender;
  }
  public void check(Settings settings,String secret)throws Exception{create(settings,secret).testConnection();}
}
