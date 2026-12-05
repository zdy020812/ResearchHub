package com.researchhub.community;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class CommunityController {
  final CommunityService posts;
  final CommunityActivity activity;
  final CommunityImages images;
  final AuthService auth;
  public CommunityController(CommunityService posts,CommunityActivity activity,CommunityImages images,AuthService auth){this.posts=posts;this.activity=activity;this.images=images;this.auth=auth;}
  String request(HttpServletRequest r){return Objects.toString(r.getAttribute("requestId"),"");}
  public record Revision(long revision){}
  public record Comment(String body){}
  public record Moderation(long revision,boolean hidden,String reason){}
  @GetMapping("/api/posts") public Map<String,Object> list(HttpServletRequest r,@RequestParam(defaultValue="latest")String mode,@RequestParam(defaultValue="")String cursor,@RequestParam(defaultValue="")String search,@RequestParam(defaultValue="")String tag,@RequestParam(required=false)Long author,@RequestParam(defaultValue="12")int size){return posts.list(auth.current(r),mode,cursor,search.strip(),tag.strip(),author,size);}
  @GetMapping("/api/feed") public Map<String,Object> feed(HttpServletRequest r,@RequestParam(defaultValue="")String cursor,@RequestParam(defaultValue="12")int size){return posts.list(auth.current(r),"following",cursor,"","",null,size);}
  @PostMapping("/api/posts") @ResponseStatus(HttpStatus.CREATED) public Map<String,Object> create(HttpServletRequest r,@RequestHeader(value="Idempotency-Key",required=false)String key,@RequestBody CommunityService.Edit body){return posts.create(auth.current(r),body,key,request(r));}
  @GetMapping("/api/posts/{id}") public Map<String,Object> detail(HttpServletRequest r,@PathVariable long id){return posts.detail(auth.current(r),id);}
  @PutMapping("/api/posts/{id}") public Map<String,Object> edit(HttpServletRequest r,@PathVariable long id,@RequestBody CommunityService.Edit body){return posts.edit(auth.current(r),id,body,request(r));}
  @PostMapping("/api/posts/{id}/withdraw") public Map<String,String> withdraw(HttpServletRequest r,@PathVariable long id,@RequestBody Revision body){posts.withdraw(auth.current(r),id,body.revision(),request(r));return Map.of("message","已撤回为私密草稿");}
  @DeleteMapping("/api/posts/{id}") public Map<String,String> delete(HttpServletRequest r,@PathVariable long id,@RequestParam long revision){posts.delete(auth.current(r),id,revision,request(r));return Map.of("message","笔记已删除");}
  @PutMapping("/api/posts/{id}/like") public Map<String,Object> like(HttpServletRequest r,@PathVariable long id){return posts.reaction(auth.current(r),id,"LIKE",true);}
  @DeleteMapping("/api/posts/{id}/like") public Map<String,Object> unlike(HttpServletRequest r,@PathVariable long id){return posts.reaction(auth.current(r),id,"LIKE",false);}
  @PutMapping("/api/posts/{id}/favorite") public Map<String,Object> favorite(HttpServletRequest r,@PathVariable long id){return posts.reaction(auth.current(r),id,"FAVORITE",true);}
  @DeleteMapping("/api/posts/{id}/favorite") public Map<String,Object> unfavorite(HttpServletRequest r,@PathVariable long id){return posts.reaction(auth.current(r),id,"FAVORITE",false);}
  @GetMapping("/api/posts/{id}/likes") public List<Map<String,Object>> likers(HttpServletRequest r,@PathVariable long id){return posts.likers(auth.current(r),id);}
  @GetMapping("/api/posts/{id}/comments") public Map<String,Object> comments(HttpServletRequest r,@PathVariable long id,@RequestParam(defaultValue="0")long after,@RequestParam(defaultValue="20")int size){return posts.comments(auth.current(r),id,after,size);}
  @PostMapping("/api/posts/{id}/comments") @ResponseStatus(HttpStatus.CREATED) public Map<String,Object> comment(HttpServletRequest r,@PathVariable long id,@RequestBody Comment body){return posts.comment(auth.current(r),id,body.body());}
  @DeleteMapping("/api/comments/{id}") public Map<String,String> deleteComment(HttpServletRequest r,@PathVariable long id){posts.deleteComment(auth.current(r),id,request(r));return Map.of("message","评论已删除");}
  @GetMapping("/api/community/members/{id}") public Map<String,Object> member(HttpServletRequest r,@PathVariable long id){return posts.profile(auth.current(r),id);}
  @PutMapping("/api/users/{id}/follow") public Map<String,Object> follow(HttpServletRequest r,@PathVariable long id){return posts.follow(auth.current(r),id,true);}
  @DeleteMapping("/api/users/{id}/follow") public Map<String,Object> unfollow(HttpServletRequest r,@PathVariable long id){return posts.follow(auth.current(r),id,false);}
  @GetMapping("/api/users/{id}/common-follows") public List<Map<String,Object>> common(HttpServletRequest r,@PathVariable long id){return posts.common(auth.current(r),id);}
  @GetMapping("/api/checkins") public Map<String,Object> calendar(HttpServletRequest r,@RequestParam(required=false)String month){return activity.calendar(auth.current(r),month==null?java.time.YearMonth.from(activity.clock.today()).toString():month);}
  @PostMapping("/api/community/visit") public Map<String,String> visit(HttpServletRequest r){activity.visit(auth.current(r));return Map.of("message","访问已记录");}
  @PostMapping(value="/api/community/images",consumes=MediaType.MULTIPART_FORM_DATA_VALUE) @ResponseStatus(HttpStatus.CREATED) public Map<String,String> upload(HttpServletRequest r,@RequestPart("file")MultipartFile file){return images.upload(auth.current(r),file);}
  @GetMapping("/api/community/images/{id}") public ResponseEntity<Resource> image(HttpServletRequest r,@PathVariable String id){return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff").body(images.content(auth.current(r),id));}
  @GetMapping("/api/admin/posts") public Map<String,Object> adminList(HttpServletRequest r,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="15")int size){return posts.adminList(auth.admin(r),page,size);}
  @GetMapping("/api/admin/posts/{id}") public Map<String,Object> adminDetail(HttpServletRequest r,@PathVariable long id){return posts.adminDetail(auth.admin(r),id);}
  @GetMapping("/api/admin/posts/{id}/audit") public List<Map<String,Object>> audit(HttpServletRequest r,@PathVariable long id){return posts.auditLog(auth.admin(r),id);}
  @PostMapping("/api/admin/posts/{id}/hide") public Map<String,Object> moderate(HttpServletRequest r,@PathVariable long id,@RequestBody Moderation body){return posts.moderate(auth.admin(r),id,body.revision(),body.hidden(),body.reason(),request(r));}
  @GetMapping("/api/admin/statistics") public Map<String,Object> statistics(HttpServletRequest r,@RequestParam(defaultValue="7")int days){return activity.statistics(auth.admin(r),days);}
}
