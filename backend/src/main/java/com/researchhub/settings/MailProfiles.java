package com.researchhub.settings;

import com.researchhub.ai.SecretCipher;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class MailProfiles {
  public record Edit(@NotBlank @Size(max=80)String name,@NotBlank String provider,@NotBlank @Email @Size(max=254)String email,@Size(max=253)String host,@Min(1) @Max(65535)Integer port,String security,@Size(max=1024)String authorizationCode,@Min(1)Long revision) {}
  public record Selection(boolean enabled,@NotNull @Min(1)Long revision) {}
  public record Preset(String provider,String label,String host,int port,String security,List<String> domains) {}
  public static final List<Preset> PRESETS=List.of(new Preset("QQ","QQ / Foxmail","smtp.qq.com",465,"SSL",List.of("qq.com","foxmail.com")),new Preset("NETEASE_163","网易 163","smtp.163.com",465,"SSL",List.of("163.com")),new Preset("NETEASE_126","网易 126","smtp.126.com",465,"SSL",List.of("126.com")),new Preset("NETEASE_YEAH","网易 Yeah","smtp.yeah.net",465,"SSL",List.of("yeah.net")),new Preset("CUSTOM","其他 SMTP","",465,"SSL",List.of()));
  public record Delivery(SmtpTransportFactory.Settings settings,String secret){@Override public String toString(){return "MailDelivery[redacted]";}}
  private final JdbcTemplate jdbc;private final SecretCipher cipher;private final TransactionTemplate tx;private final SmtpTransportFactory transport;private final String namespace,legacyFrom;
  public MailProfiles(JdbcTemplate jdbc,SecretCipher cipher,TransactionTemplate tx,SmtpTransportFactory transport,@Value("${app.redis-prefix}")String namespace,@Value("${app.mail-from}")String legacyFrom){this.jdbc=jdbc;this.cipher=cipher;this.tx=tx;this.transport=transport;this.namespace=namespace;this.legacyFrom=legacyFrom;}
  private void admin(User actor){if(actor.role!=1)throw new ApiException(403,"FORBIDDEN","无管理权限");}
  private Map<String,Object> selection(){return jdbc.queryForList("SELECT * FROM mail_selection WHERE namespace=?",namespace).stream().findFirst().orElseGet(()->Map.of("mode","ENV"));}
  private Map<String,Object> lock(){jdbc.update("INSERT IGNORE INTO mail_selection(namespace,mode) VALUES(?,'ENV')",namespace);return jdbc.queryForMap("SELECT * FROM mail_selection WHERE namespace=? FOR UPDATE",namespace);}
  private Map<String,Object> row(String id,boolean locked){return jdbc.queryForList("SELECT * FROM mail_profile WHERE id=? AND namespace=?"+(locked?" FOR UPDATE":""),id,namespace).stream().findFirst().orElseThrow(()->new ApiException(404,"MAIL_PROFILE_NOT_FOUND","邮箱配置不存在"));}
  private void revision(Map<String,Object> row,Long expected){if(expected==null||expected.longValue()!=((Number)row.get("revision")).longValue())throw new ApiException(409,"MAIL_PROFILE_CHANGED","配置已被修改，请刷新后重试");}
  private SmtpTransportFactory.Settings settings(Map<String,Object> row){return new SmtpTransportFactory.Settings((String)row.get("host"),((Number)row.get("port")).intValue(),(String)row.get("email"),(String)row.get("security"));}
  private String encrypt(String value,String id){try{return cipher.encrypt(value,"mail:"+id);}catch(ApiException e){throw new ApiException(503,"MAIL_SECRET_UNAVAILABLE","邮件凭据无法加密，请检查服务端加密主密钥");}}
  private String decrypt(Map<String,Object> row){try{return cipher.decrypt((String)row.get("secret_cipher"),"mail:"+row.get("id"));}catch(ApiException e){throw new ApiException(503,"MAIL_SECRET_UNAVAILABLE","邮件凭据无法读取，请检查服务端加密主密钥");}}
  private void check(SmtpTransportFactory.Settings settings,String code){try{transport.check(settings,code);}catch(Exception e){throw new ApiException(400,"MAIL_CONNECTION_FAILED","SMTP 连接或认证未通过，请检查服务是否开启、邮箱、授权码及网络；当前启用项保持不变");}}
  private Map<String,Object> publicRow(Map<String,Object> row,Map<String,Object> selected){var result=new LinkedHashMap<String,Object>();for(String key:List.of("id","name","provider","email","host","port","security","revision"))result.put(key,row.get(key));result.put("hasSecret",true);result.put("active","DATABASE".equals(selected.get("mode"))&&row.get("id").equals(selected.get("profile_id")));return result;}
  public Map<String,Object> list(){var selected=selection();return Map.of("profiles",jdbc.queryForList("SELECT * FROM mail_profile WHERE namespace=? ORDER BY created_at,id",namespace).stream().map(row->publicRow(row,selected)).toList(),"mode",selected.get("mode"),"legacyFrom",legacyFrom,"presets",PRESETS,"encryptionReady",cipher.ready());}
  public String save(User actor,String id,Edit edit,String request){
    admin(actor);var preset=PRESETS.stream().filter(p->p.provider().equals(edit.provider())).findFirst().orElseThrow(()->new ApiException(400,"BAD_MAIL_PROVIDER","请选择支持的邮箱服务商"));String email=AuthService.normalizeEmail(edit.email());
    if(!preset.domains().isEmpty()&&preset.domains().stream().noneMatch(domain->email.endsWith("@"+domain)))throw new ApiException(400,"BAD_MAIL_PROVIDER","邮箱地址与服务商不匹配，请选择对应服务商或其他 SMTP");
    boolean custom=preset.provider().equals("CUSTOM");var settings=new SmtpTransportFactory.Settings(custom?Objects.toString(edit.host(),"").trim().toLowerCase(Locale.ROOT):preset.host(),custom?(edit.port()==null?465:edit.port()):preset.port(),email,custom?Objects.toString(edit.security(),"SSL"):preset.security());if(custom)transport.validate(settings);
    var before=id==null?null:row(id,false);if(before!=null)revision(before,edit.revision());String target=id==null?UUID.randomUUID().toString():id;String code=Objects.toString(edit.authorizationCode(),"").trim();
    if(code.chars().anyMatch(Character::isISOControl))throw new ApiException(400,"BAD_MAIL_SECRET","授权码格式无效");
    if(code.isBlank()&&(before==null||!settings.equals(settings(before))||!edit.provider().equals(before.get("provider"))))throw new ApiException(400,"MAIL_SECRET_REQUIRED","新增邮箱或变更邮箱/SMTP 地址时必须输入对应授权码");
    String encrypted=code.isBlank()?(String)before.get("secret_cipher"):encrypt(code,target);var selected=selection();boolean active=id!=null&&id.equals(selected.get("profile_id"));if(active)check(settings,code.isBlank()?decrypt(before):code);
    tx.executeWithoutResult(status->{var current=lock();if(before!=null){var latest=row(id,true);revision(latest,edit.revision());if(id.equals(current.get("profile_id"))&&!active)throw new ApiException(409,"MAIL_PROFILE_CHANGED","配置刚被启用，请刷新并重新保存");}
      if(before==null)jdbc.update("INSERT INTO mail_profile(id,namespace,name,provider,email,host,port,security,secret_cipher) VALUES(?,?,?,?,?,?,?,?,?)",target,namespace,edit.name().trim(),edit.provider(),email,settings.host(),settings.port(),settings.security(),encrypted);
      else jdbc.update("UPDATE mail_profile SET name=?,provider=?,email=?,host=?,port=?,security=?,secret_cipher=?,revision=revision+1 WHERE id=? AND namespace=?",edit.name().trim(),edit.provider(),email,settings.host(),settings.port(),settings.security(),encrypted,id,namespace);
      audit(actor,"MAIL_PROFILE_SAVE",request);
    });return target;
  }
  public void activate(User actor,String id,Selection change,String request){
    admin(actor);var before=row(id,false);revision(before,change.revision());if(change.enabled())check(settings(before),decrypt(before));
    tx.executeWithoutResult(status->{lock();revision(row(id,true),change.revision());if(change.enabled())jdbc.update("UPDATE mail_selection SET mode='DATABASE',profile_id=? WHERE namespace=?",id,namespace);else jdbc.update("UPDATE mail_selection SET mode='DISABLED',profile_id=NULL WHERE namespace=? AND profile_id=?",namespace,id);audit(actor,change.enabled()?"MAIL_PROFILE_ACTIVATE":"MAIL_PROFILE_DISABLE",request);});
  }
  public void delete(User actor,String id,Long expected,String request){admin(actor);tx.executeWithoutResult(status->{var selected=lock();revision(row(id,true),expected);if(id.equals(selected.get("profile_id")))throw new ApiException(409,"MAIL_PROFILE_ACTIVE","请先切换或停用当前邮箱，再删除配置");jdbc.update("DELETE FROM mail_profile WHERE namespace=? AND id=?",namespace,id);audit(actor,"MAIL_PROFILE_DELETE",request);});}
  public Map<String,Object> test(User actor,String id,Long expected,String request){admin(actor);var row=row(id,false);revision(row,expected);check(settings(row),decrypt(row));audit(actor,"MAIL_PROFILE_TEST",request);return Map.of("ok",true,"message","SMTP 连接与认证成功，未发送邮件");}
  public Delivery delivery(){
    var rows=jdbc.queryForList("SELECT s.mode,p.* FROM mail_selection s LEFT JOIN mail_profile p ON p.id=s.profile_id AND p.namespace=s.namespace WHERE s.namespace=?",namespace);
    if(rows.isEmpty()||"ENV".equals(rows.get(0).get("mode")))return null;var row=rows.get(0);if(!"DATABASE".equals(row.get("mode"))||row.get("id")==null)throw new ApiException(503,"MAIL_DISABLED","验证码邮件发送暂未启用");return new Delivery(settings(row),decrypt(row));
  }
  public void importEnvironment(SmtpTransportFactory.Settings settings,String code,String provider){
    if(!cipher.ready())return;
    tx.executeWithoutResult(status->{var selected=lock();if(!"ENV".equals(selected.get("mode"))||jdbc.queryForObject("SELECT COUNT(*) FROM mail_profile WHERE namespace=?",Integer.class,namespace)>0)return;String id=UUID.randomUUID().toString();jdbc.update("INSERT INTO mail_profile(id,namespace,name,provider,email,host,port,security,secret_cipher) VALUES(?,?,?,?,?,?,?,?,?)",id,namespace,"原发件邮箱",provider,settings.email(),settings.host(),settings.port(),settings.security(),encrypt(code,id));jdbc.update("UPDATE mail_selection SET mode='DATABASE',profile_id=? WHERE namespace=?",id,namespace);jdbc.update("INSERT INTO audit_log(action,request_id) VALUES('MAIL_ENV_IMPORT',?)","mail-bootstrap:"+AuthService.hash(namespace).substring(0,16));});
  }
  private void audit(User actor,String action,String request){jdbc.update("INSERT INTO audit_log(actor_id,action,request_id) VALUES(?,?,?)",actor.id,action,request);}
}
