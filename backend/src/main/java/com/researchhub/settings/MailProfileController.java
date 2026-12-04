package com.researchhub.settings;
import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/admin/mail-profiles")
public class MailProfileController {
  private final MailProfiles profiles;private final AuthService auth;
  public MailProfileController(MailProfiles profiles,AuthService auth){this.profiles=profiles;this.auth=auth;}
  private String rid(HttpServletRequest r){return String.valueOf(r.getAttribute("requestId"));}
  public record Revision(Long revision) {}
  @GetMapping public Map<String,Object> list(HttpServletRequest r){auth.admin(r);return profiles.list();}
  @PostMapping public Map<String,String> create(HttpServletRequest r,@Valid @RequestBody MailProfiles.Edit body){return Map.of("id",profiles.save(auth.admin(r),null,body,rid(r)));}
  @PutMapping("/{id}") public Map<String,String> update(HttpServletRequest r,@PathVariable String id,@Valid @RequestBody MailProfiles.Edit body){return Map.of("id",profiles.save(auth.admin(r),id,body,rid(r)));}
  @PostMapping("/{id}/activate") public Map<String,Boolean> activate(HttpServletRequest r,@PathVariable String id,@Valid @RequestBody MailProfiles.Selection body){profiles.activate(auth.admin(r),id,body,rid(r));return Map.of("ok",true);}
  @PostMapping("/{id}/test") public Map<String,Object> test(HttpServletRequest r,@PathVariable String id,@RequestBody Revision body){return profiles.test(auth.admin(r),id,body.revision(),rid(r));}
  @DeleteMapping("/{id}") public Map<String,Boolean> delete(HttpServletRequest r,@PathVariable String id,@RequestParam Long revision){profiles.delete(auth.admin(r),id,revision,rid(r));return Map.of("ok",true);}
}
