package com.researchhub.ai;
import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/admin/models")
public class ModelController {
 private final ModelService models;private final AuthService auth;
 public ModelController(ModelService models,AuthService auth){this.models=models;this.auth=auth;}
 private String rid(HttpServletRequest r){return String.valueOf(r.getAttribute("requestId"));}
 @GetMapping public Map<String,Object> list(HttpServletRequest r){auth.admin(r);return models.list();}
 @PostMapping public Map<String,String> create(HttpServletRequest r,@Valid @RequestBody ModelService.Edit edit){return Map.of("id",models.save(auth.admin(r),null,edit,rid(r)));}
 @PutMapping("/{id}") public Map<String,String> edit(HttpServletRequest r,@PathVariable String id,@Valid @RequestBody ModelService.Edit edit){return Map.of("id",models.save(auth.admin(r),id,edit,rid(r)));}
 @PostMapping("/{id}/activate") public Map<String,Boolean> activate(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Boolean> body){models.activate(auth.admin(r),id,Boolean.TRUE.equals(body.get("enabled")),rid(r));return Map.of("ok",true);}
 @PostMapping("/{id}/test") public Map<String,Object> test(HttpServletRequest r,@PathVariable String id){auth.admin(r);return models.connection(id);}
 @DeleteMapping("/{id}") public Map<String,Boolean> delete(HttpServletRequest r,@PathVariable String id){models.delete(auth.admin(r),id,rid(r));return Map.of("ok",true);}
}
