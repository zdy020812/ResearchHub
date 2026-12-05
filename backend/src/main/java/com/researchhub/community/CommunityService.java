package com.researchhub.community;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CommunityService {
  public record Edit(String title,String body,List<String> tags,String visibility,Boolean publicConsent,Long revision) {}
  final JdbcTemplate db;
  final TransactionTemplate tx;
  final CommunityProjection projection;
  final CommunityClock clock;
  final String ns;
  final ObjectMapper json;
  final StringRedisTemplate redis;
  static final Pattern IMAGE=Pattern.compile("/api/community/images/([a-f0-9-]{36})");
  static final String PUBLIC="p.visibility='PUBLIC' AND p.hidden=FALSE AND p.deleted=FALSE AND u.status=1";
  public CommunityService(JdbcTemplate db,TransactionTemplate tx,CommunityProjection projection,
      CommunityClock clock,ObjectMapper json,StringRedisTemplate redis,@Value("${app.redis-prefix}")String ns) {
    this.db=db;this.tx=tx;this.projection=projection;this.clock=clock;this.json=json;this.redis=redis;this.ns=ns;
  }
  Timestamp now(){return Timestamp.from(clock.now());}
  ApiException missing(){return new ApiException(404,"POST_NOT_FOUND","笔记不存在或已撤回公开");}
  void admin(User user){if(user.role!=1)throw new ApiException(403,"ADMIN_REQUIRED","需要管理员权限");}
  void actor(User user){if(db.queryForList("SELECT id FROM app_user WHERE id=? AND status=1 FOR UPDATE",user.id).isEmpty())throw new ApiException(403,"ACCOUNT_DISABLED","账号已停用");}
  long insert(String sql,Object... args){
    var holder=new GeneratedKeyHolder();
    db.update(connection->{var statement=connection.prepareStatement(sql,Statement.RETURN_GENERATED_KEYS);for(int i=0;i<args.length;i++)statement.setObject(i+1,args[i]);return statement;},holder);
    return Objects.requireNonNull(holder.getKey()).longValue();
  }
  String stringify(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
  List<String> tags(Object value){try{return json.readValue(value.toString(),new TypeReference<List<String>>(){});}catch(Exception e){throw new IllegalStateException(e);}}
  Edit validate(Edit edit){
    if(edit==null||edit.title()==null||edit.title().isBlank()||edit.title().strip().length()>160||edit.body()==null||edit.body().isBlank()||edit.body().length()>200000)throw new ApiException(400,"BAD_POST","填写标题（最多160字）和 Markdown 正文（最多20万字符）");
    if(!Set.of("PRIVATE","PUBLIC").contains(Objects.toString(edit.visibility(),"")))throw new ApiException(400,"BAD_VISIBILITY","请选择私密草稿或公开笔记");
    if(edit.visibility().equals("PUBLIC")&&!Boolean.TRUE.equals(edit.publicConsent()))throw new ApiException(400,"PUBLIC_CONSENT_REQUIRED","公开前请确认这些内容可以向所有已登录成员展示");
    var clean=new LinkedHashSet<String>();
    for(String tag:edit.tags()==null?List.<String>of():edit.tags()){
      if(tag==null||tag.strip().isEmpty()||tag.strip().length()>20||tag.codePoints().anyMatch(Character::isISOControl))throw new ApiException(400,"BAD_TAG","标签不能为空且最多20字");clean.add(tag.strip());
    }
    if(clean.size()>5)throw new ApiException(400,"BAD_TAG","最多添加5个标签");
    return new Edit(edit.title().strip(),edit.body(),List.copyOf(clean),edit.visibility(),Boolean.TRUE.equals(edit.publicConsent()),edit.revision());
  }
  Map<String,Object> row(long id,boolean lock){
    var rows=db.queryForList("SELECT p.*,u.nickname,u.avatar,u.status AS author_status FROM community_post p JOIN app_user u ON u.id=p.author_id WHERE p.namespace=? AND p.id=? AND p.deleted=FALSE"+(lock?" FOR UPDATE":""),ns,id);
    if(rows.isEmpty())throw missing();return rows.get(0);
  }
  boolean publicRow(Map<String,Object> p){return p.get("visibility").equals("PUBLIC")&&!Boolean.TRUE.equals(p.get("hidden"))&&((Number)p.get("author_status")).intValue()==1;}
  Map<String,Object> readable(User user,long id){var p=row(id,false);if(((Number)p.get("author_id")).longValue()!=user.id&&!publicRow(p))throw missing();return p;}
  Map<String,Object> owned(User user,long id){var p=row(id,true);if(((Number)p.get("author_id")).longValue()!=user.id)throw missing();return p;}
  void revision(Map<String,Object> p,Long revision){if(revision==null||revision<1||((Number)p.get("revision")).longValue()!=revision)throw new ApiException(409,"POST_CHANGED","笔记已更新，请重新打开后再保存");}
  void audit(User user,Long post,String action,String reason,String request){db.update("INSERT INTO community_audit(namespace,actor_id,post_id,action,reason,request_id,created_at) VALUES(?,?,?,?,?,?,?)",ns,user.id,post,action,reason,Objects.toString(request,"").substring(0,Math.min(80,Objects.toString(request,"").length())),now());}
  void attachImages(User user,long id,String body){
    var ids=new LinkedHashSet<String>();var matcher=IMAGE.matcher(body);while(matcher.find())ids.add(matcher.group(1));
    if(ids.size()>32)throw new ApiException(400,"TOO_MANY_IMAGES","一篇笔记最多32张图片");
    for(String image:ids){
      var rows=db.queryForList("SELECT owner_id,post_id FROM community_image WHERE namespace=? AND id=? FOR UPDATE",ns,image);
      if(rows.isEmpty()||((Number)rows.get(0).get("owner_id")).longValue()!=user.id||(rows.get(0).get("post_id")!=null&&((Number)rows.get(0).get("post_id")).longValue()!=id))throw new ApiException(400,"BAD_POST_IMAGE","请使用你为这篇笔记上传的图片");
      db.update("UPDATE community_image SET post_id=? WHERE namespace=? AND id=?",id,ns,image);
    }
    for(var image:db.queryForList("SELECT id FROM community_image WHERE namespace=? AND post_id=?",ns,id))if(!ids.contains(image.get("id").toString()))db.update("UPDATE community_image SET post_id=NULL,created_at=? WHERE id=? AND namespace=?",now(),image.get("id"),ns);
  }
  void published(long id){long seq=insert("INSERT INTO community_publication(namespace,post_id,created_at) VALUES(?,?,?)",ns,id,now());db.update("UPDATE community_post SET publish_seq=?,published_at=? WHERE namespace=? AND id=?",seq,now(),ns,id);}
  public Map<String,Object> create(User user,Edit input,String key,String request){
    Edit edit=validate(input);
    if(key==null||!key.matches("[A-Za-z0-9_-]{8,80}"))throw new ApiException(400,"IDEMPOTENCY_REQUIRED","提交需要有效的请求标识");
    String hash=CommunityProjection.hash(stringify(edit));
    long id=Objects.requireNonNull(tx.execute(s->{
      actor(user);
      var existing=db.queryForList("SELECT id,request_hash FROM community_post WHERE namespace=? AND author_id=? AND idempotency_key=?",ns,user.id,key);
      if(!existing.isEmpty()){if(!existing.get(0).get("request_hash").equals(hash))throw new ApiException(409,"IDEMPOTENCY_CONFLICT","相同请求标识对应了不同笔记");return ((Number)existing.get(0).get("id")).longValue();}
      long created=insert("INSERT INTO community_post(namespace,author_id,title,body,tags_json,visibility,public_consent,idempotency_key,request_hash,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",ns,user.id,edit.title(),edit.body(),stringify(edit.tags()),edit.visibility(),edit.publicConsent(),key,hash,now(),now());
      attachImages(user,created,edit.body());if(edit.visibility().equals("PUBLIC"))published(created);
      projection.postChanged(user.id);audit(user,created,edit.visibility().equals("PUBLIC")?"POST_PUBLISH":"POST_DRAFT","",request);return created;
    }));
    return detail(user,id);
  }
  public Map<String,Object> edit(User user,long id,Edit input,String request){
    Edit edit=validate(input);
    tx.executeWithoutResult(s->{actor(user);var p=owned(user,id);revision(p,edit.revision());
      db.update("UPDATE community_post SET title=?,body=?,tags_json=?,visibility=?,public_consent=?,revision=revision+1,updated_at=? WHERE namespace=? AND id=?",edit.title(),edit.body(),stringify(edit.tags()),edit.visibility(),edit.publicConsent(),now(),ns,id);
      attachImages(user,id,edit.body());
      if(edit.visibility().equals("PUBLIC")&&!p.get("visibility").equals("PUBLIC"))published(id);
      projection.postChanged(user.id);audit(user,id,"POST_EDIT","",request);
    });return detail(user,id);
  }
  public void withdraw(User user,long id,long revision,String request){tx.executeWithoutResult(s->{actor(user);var p=owned(user,id);revision(p,revision);db.update("UPDATE community_post SET visibility='PRIVATE',public_consent=FALSE,revision=revision+1,updated_at=? WHERE namespace=? AND id=?",now(),ns,id);projection.postChanged(user.id);audit(user,id,"POST_WITHDRAW","",request);});}
  public void delete(User user,long id,long revision,String request){tx.executeWithoutResult(s->{actor(user);var p=owned(user,id);revision(p,revision);db.update("UPDATE community_post SET deleted=TRUE,revision=revision+1,updated_at=? WHERE namespace=? AND id=?",now(),ns,id);projection.postChanged(user.id);audit(user,id,"POST_DELETE","",request);});}
  Map<String,Object> author(Map<String,Object> row){
    long id=((Number)row.get("author_id")).longValue();String nickname=Objects.toString(row.get("nickname"),"").strip();
    var result=new LinkedHashMap<String,Object>();result.put("id",id);result.put("name",nickname.isEmpty()?"成员 "+id:nickname);result.put("avatar",row.get("avatar"));return result;
  }
  String instant(Object timestamp){if(timestamp==null)return null;return (timestamp instanceof LocalDateTime time?time.toInstant(ZoneOffset.UTC):((Timestamp)timestamp).toInstant()).toString();}
  Map<String,Object> view(User user,Map<String,Object> p,boolean body){
    long id=((Number)p.get("id")).longValue();var result=new LinkedHashMap<String,Object>();
    for(String field:List.of("id","title","visibility","hidden","revision","publish_seq","moderation_reason"))result.put(field,p.get(field));
    result.put("author",author(p));result.put("tags",tags(p.get("tags_json")));result.put("createdAt",instant(p.get("created_at")));result.put("publishedAt",instant(p.get("published_at")));result.put("updatedAt",instant(p.get("updated_at")));
    String text=p.get("body").toString();result.put("excerpt",text.substring(0,Math.min(240,text.length())));if(body)result.put("body",text);
    var counts=db.queryForMap("SELECT (SELECT COUNT(*) FROM community_reaction r JOIN app_user u ON u.id=r.user_id AND u.status=1 WHERE r.namespace=? AND r.post_id=? AND r.kind='LIKE') AS likes,(SELECT COUNT(*) FROM community_reaction r JOIN app_user u ON u.id=r.user_id AND u.status=1 WHERE r.namespace=? AND r.post_id=? AND r.kind='FAVORITE') AS favorites,(SELECT COUNT(*) FROM community_comment c JOIN app_user u ON u.id=c.author_id AND u.status=1 WHERE c.namespace=? AND c.post_id=? AND c.deleted=FALSE) AS comments",ns,id,ns,id,ns,id);
    result.putAll(counts);result.put("liked",count("SELECT COUNT(*) FROM community_reaction WHERE namespace=? AND post_id=? AND user_id=? AND kind='LIKE'",ns,id,user.id)>0);result.put("favorited",count("SELECT COUNT(*) FROM community_reaction WHERE namespace=? AND post_id=? AND user_id=? AND kind='FAVORITE'",ns,id,user.id)>0);
    result.put("following",count("SELECT COUNT(*) FROM community_follow WHERE namespace=? AND follower_id=? AND followee_id=?",ns,user.id,p.get("author_id"))>0);result.put("mine",((Number)p.get("author_id")).longValue()==user.id);return result;
  }
  public Map<String,Object> detail(User user,long id){return view(user,readable(user,id),true);}
  long count(String query,Object... args){return Objects.requireNonNull(db.queryForObject(query,Long.class,args));}
  long cursor(String value){if(value==null||value.isEmpty())return Long.MAX_VALUE;try{long n=Long.parseLong(value);if(n<1)throw new NumberFormatException();return n;}catch(NumberFormatException e){throw new ApiException(400,"BAD_CURSOR","分页游标无效");}}
  public Map<String,Object> list(User user,String mode,String before,String search,String tag,Long author,int size){
    if(!Set.of("latest","following","hot","mine","favorites").contains(mode)||size<1||size>30||search.length()>100||tag.length()>20)throw new ApiException(400,"BAD_POST_QUERY","笔记查询条件无效");
    long cursor=cursor(before);List<Map<String,Object>> rows;
    if(mode.equals("hot")){
      var ordered=new ArrayList<Long>();
      if(projection.ensure("HOT",clock.today().toString()))try{var ids=redis.opsForZSet().reverseRange(projection.key("HOT",clock.today().toString()),0,199);if(ids!=null)ids.forEach(id->ordered.add(Long.parseLong(id)));}catch(org.springframework.dao.DataAccessException ignored){}
      if(ordered.isEmpty())projection.hotRows().forEach(r->ordered.add(((Number)r.get("id")).longValue()));
      rows=new ArrayList<>();
      for(long id:ordered){try{var p=readable(user,id);if(publicRow(p)&&matches(p,search,tag,author))rows.add(p);}catch(ApiException ignored){}if(rows.size()==30)break;}
      return Map.of("items",rows.stream().map(p->view(user,p,false)).toList(),"nextCursor","","rankingRule","近7天发布的公开笔记；热度 = 点赞×2 + 收藏×3 + 有效评论数");
    }
    if(mode.equals("following")&&search.isEmpty()&&tag.isEmpty()&&author==null&&projection.ensure("FEED",user.id.toString())){
      try {return feed(user,cursor,size);}catch(org.springframework.dao.DataAccessException ignored){}
    }
    String order=mode.equals("mine")?"p.id":"p.publish_seq";
    var args=new ArrayList<Object>(List.of(ns));String where="p.namespace=? AND ";
    if(mode.equals("mine")){where+="p.author_id=? AND p.deleted=FALSE";args.add(user.id);}else{where+=PUBLIC;}
    if(mode.equals("following")){where+=" AND EXISTS(SELECT 1 FROM community_follow f WHERE f.namespace=p.namespace AND f.follower_id=? AND f.followee_id=p.author_id)";args.add(user.id);}
    if(mode.equals("favorites")){where+=" AND EXISTS(SELECT 1 FROM community_reaction r WHERE r.namespace=p.namespace AND r.post_id=p.id AND r.user_id=? AND r.kind='FAVORITE')";args.add(user.id);}
    if(!search.isEmpty()){where+=" AND (LOCATE(?,p.title)>0 OR LOCATE(?,p.body)>0)";args.add(search);args.add(search);}
    if(!tag.isEmpty()){where+=" AND JSON_CONTAINS(p.tags_json,JSON_QUOTE(?))";args.add(tag);}
    if(author!=null){where+=" AND p.author_id=?";args.add(author);}
    args.add(cursor);args.add(size+1);
    rows=db.queryForList("SELECT p.*,u.nickname,u.avatar,u.status AS author_status FROM community_post p JOIN app_user u ON u.id=p.author_id WHERE "+where+" AND "+order+"<? ORDER BY "+order+" DESC LIMIT ?",args.toArray());
    boolean more=rows.size()>size;if(more)rows=rows.subList(0,size);
    String next=more?rows.get(rows.size()-1).get(mode.equals("mine")?"id":"publish_seq").toString():"";
    return Map.of("items",rows.stream().map(p->view(user,p,false)).toList(),"nextCursor",next);
  }
  boolean matches(Map<String,Object> p,String search,String tag,Long author){return (search.isEmpty()||p.get("title").toString().contains(search)||p.get("body").toString().contains(search))&&(tag.isEmpty()||tags(p.get("tags_json")).contains(tag))&&(author==null||((Number)p.get("author_id")).longValue()==author);}
  Map<String,Object> feed(User user,long before,int size){
    var result=new ArrayList<Map<String,Object>>();long scan=before;boolean more=false;
    for(int batch=0;batch<20&&result.size()<=size;batch++){
      var candidates=redis.opsForZSet().reverseRangeByScoreWithScores(projection.key("FEED",user.id.toString()),0,(double)scan-1,0,50);
      if(candidates==null||candidates.isEmpty()){more=false;break;}
      for(var candidate:candidates){
        scan=Objects.requireNonNull(candidate.getScore()).longValue();long id=Long.parseLong(Objects.requireNonNull(candidate.getValue()));
        try{var p=row(id,false);if(publicRow(p)&&count("SELECT COUNT(*) FROM community_follow WHERE namespace=? AND follower_id=? AND followee_id=?",ns,user.id,p.get("author_id"))>0){result.add(p);if(result.size()>size)break;}}catch(ApiException ignored){}
      }
      more=candidates.size()==50;
      if(candidates.size()<50||result.size()>size)break;
    }
    boolean extra=result.size()>size;if(extra)result.remove(result.size()-1);
    String next=extra?result.get(result.size()-1).get("publish_seq").toString():more?String.valueOf(scan):"";
    return Map.of("items",result.stream().map(p->view(user,p,false)).toList(),"nextCursor",next);
  }
  public Map<String,Object> reaction(User user,long id,String kind,boolean enabled){
    if(!Set.of("LIKE","FAVORITE").contains(kind))throw new IllegalArgumentException();
    tx.executeWithoutResult(s->{actor(user);var p=row(id,true);if(!publicRow(p))throw missing();
      if(enabled)db.update("INSERT IGNORE INTO community_reaction(namespace,post_id,user_id,kind,created_at) VALUES(?,?,?,?,?)",ns,id,user.id,kind,now());else db.update("DELETE FROM community_reaction WHERE namespace=? AND post_id=? AND user_id=? AND kind=?",ns,id,user.id,kind);
      if(kind.equals("LIKE"))projection.touch("LIKES",String.valueOf(id));projection.touch("HOT",clock.today().toString());
    });return detail(user,id);
  }
  public List<Map<String,Object>> likers(User user,long id){
    if(!publicRow(readable(user,id)))throw missing();List<Long> ids=new ArrayList<>();
    if(projection.ensure("LIKES",String.valueOf(id)))try{var cached=redis.opsForZSet().reverseRange(projection.key("LIKES",String.valueOf(id)),0,49);if(cached!=null)cached.forEach(v->ids.add(Long.parseLong(v)));}catch(org.springframework.dao.DataAccessException ignored){}
    if(ids.isEmpty())db.queryForList("SELECT user_id FROM community_reaction WHERE namespace=? AND post_id=? AND kind='LIKE' ORDER BY created_at DESC,user_id DESC LIMIT 50",ns,id).forEach(r->ids.add(((Number)r.get("user_id")).longValue()));
    var result=new ArrayList<Map<String,Object>>();for(long member:ids)if(count("SELECT COUNT(*) FROM community_reaction WHERE namespace=? AND post_id=? AND user_id=? AND kind='LIKE'",ns,id,member)>0)try{result.add(profile(user,member));}catch(ApiException ignored){}return result;
  }
  public Map<String,Object> comment(User user,long id,String body){
    if(body==null||body.isBlank()||body.strip().length()>4000)throw new ApiException(400,"BAD_COMMENT","评论需填写1至4000字");
    long comment=Objects.requireNonNull(tx.execute(s->{actor(user);var p=row(id,true);if(!publicRow(p))throw missing();long created=insert("INSERT INTO community_comment(namespace,post_id,author_id,body,created_at) VALUES(?,?,?,?,?)",ns,id,user.id,body.strip(),now());projection.touch("HOT",clock.today().toString());return created;}));return Map.of("id",comment);
  }
  public Map<String,Object> comments(User user,long id,long after,int size){
    if(!publicRow(readable(user,id)))throw missing();if(after<0||size<1||size>50)throw new ApiException(400,"BAD_CURSOR","评论分页无效");
    var rows=db.queryForList("SELECT c.id,c.author_id,c.body,c.created_at,u.nickname,u.avatar FROM community_comment c JOIN app_user u ON u.id=c.author_id AND u.status=1 WHERE c.namespace=? AND c.post_id=? AND c.deleted=FALSE AND c.id>? ORDER BY c.id LIMIT ?",ns,id,after,size+1);
    boolean more=rows.size()>size;if(more)rows=rows.subList(0,size);var items=new ArrayList<Map<String,Object>>();
    for(var r:rows)items.add(Map.of("id",r.get("id"),"author",author(r),"body",r.get("body"),"createdAt",instant(r.get("created_at")),"mine",((Number)r.get("author_id")).longValue()==user.id));
    return Map.of("items",items,"nextCursor",more?rows.get(rows.size()-1).get("id").toString():"");
  }
  public void deleteComment(User user,long comment,String request){tx.executeWithoutResult(s->{actor(user);var rows=db.queryForList("SELECT * FROM community_comment WHERE namespace=? AND id=? AND deleted=FALSE FOR UPDATE",ns,comment);if(rows.isEmpty())throw missing();var c=rows.get(0);if(((Number)c.get("author_id")).longValue()!=user.id&&user.role!=1)throw missing();if(user.role==1&&((Number)c.get("author_id")).longValue()!=user.id&&!publicRow(readable(user,((Number)c.get("post_id")).longValue())))throw missing();db.update("UPDATE community_comment SET deleted=TRUE WHERE namespace=? AND id=?",ns,comment);projection.touch("HOT",clock.today().toString());audit(user,((Number)c.get("post_id")).longValue(),"COMMENT_DELETE","",request);});}
  public Map<String,Object> profile(User viewer,long id){
    var rows=db.queryForList("SELECT id AS author_id,nickname,avatar FROM app_user WHERE id=? AND status=1",id);if(rows.isEmpty())throw new ApiException(404,"MEMBER_NOT_FOUND","成员不可用");
    var result=author(rows.get(0));result.put("following",count("SELECT COUNT(*) FROM community_follow WHERE namespace=? AND follower_id=? AND followee_id=?",ns,viewer.id,id)>0);
    result.put("followers",count("SELECT COUNT(*) FROM community_follow f JOIN app_user u ON u.id=f.follower_id AND u.status=1 WHERE f.namespace=? AND f.followee_id=?",ns,id));result.put("followingCount",count("SELECT COUNT(*) FROM community_follow f JOIN app_user u ON u.id=f.followee_id AND u.status=1 WHERE f.namespace=? AND f.follower_id=?",ns,id));result.put("posts",count("SELECT COUNT(*) FROM community_post WHERE namespace=? AND author_id=? AND visibility='PUBLIC' AND hidden=FALSE AND deleted=FALSE",ns,id));return result;
  }
  public Map<String,Object> follow(User user,long target,boolean enabled){
    if(target==user.id)throw new ApiException(400,"SELF_FOLLOW","不需要关注自己");
    tx.executeWithoutResult(s->{actor(user);profile(user,target);if(enabled)db.update("INSERT IGNORE INTO community_follow(namespace,follower_id,followee_id,created_at) VALUES(?,?,?,?)",ns,user.id,target,now());else db.update("DELETE FROM community_follow WHERE namespace=? AND follower_id=? AND followee_id=?",ns,user.id,target);projection.touch("FOLLOW",user.id.toString());projection.touch("FEED",user.id.toString());});return profile(user,target);
  }
  public List<Map<String,Object>> common(User user,long target){
    profile(user,target);Set<String> ids=null;
    if(projection.ensure("FOLLOW",user.id.toString())&&projection.ensure("FOLLOW",String.valueOf(target)))try{ids=redis.opsForSet().intersect(projection.key("FOLLOW",user.id.toString()),projection.key("FOLLOW",String.valueOf(target)));}catch(org.springframework.dao.DataAccessException ignored){}
    if(ids==null){ids=new LinkedHashSet<>();for(var row:db.queryForList("SELECT a.followee_id FROM community_follow a JOIN community_follow b ON b.namespace=a.namespace AND b.followee_id=a.followee_id WHERE a.namespace=? AND a.follower_id=? AND b.follower_id=?",ns,user.id,target))ids.add(row.get("followee_id").toString());}
    var result=new ArrayList<Map<String,Object>>();for(String member:ids.stream().sorted(Comparator.comparingLong(Long::parseLong)).toList()){
      if(count("SELECT COUNT(*) FROM community_follow WHERE namespace=? AND followee_id=? AND follower_id IN (?,?)",ns,Long.parseLong(member),user.id,target)!=(user.id==target?1:2))continue;
      try{result.add(profile(user,Long.parseLong(member)));}catch(ApiException ignored){}if(result.size()==50)break;
    }return result;
  }
  public Map<String,Object> moderate(User admin,long id,long revision,boolean hidden,String reason,String request){
    admin(admin);if(reason==null||reason.isBlank()||reason.strip().length()>200)throw new ApiException(400,"REASON_REQUIRED","请填写1至200字的处理原因");
    tx.executeWithoutResult(s->{actor(admin);var p=row(id,true);if(!p.get("visibility").equals("PUBLIC"))throw missing();revision(p,revision);db.update("UPDATE community_post SET hidden=?,moderation_reason=?,revision=revision+1,updated_at=? WHERE namespace=? AND id=?",hidden,reason.strip(),now(),ns,id);projection.postChanged(((Number)p.get("author_id")).longValue());audit(admin,id,hidden?"POST_HIDE":"POST_RESTORE",reason.strip(),request);});return adminDetail(admin,id);
  }
  public Map<String,Object> adminDetail(User user,long id){admin(user);var p=row(id,false);if(!p.get("visibility").equals("PUBLIC"))throw missing();return view(user,p,true);}
  public Map<String,Object> adminList(User user,int page,int size){
    admin(user);if(page<1||size<1||size>50)throw new ApiException(400,"BAD_PAGE","分页无效");
    var rows=db.queryForList("SELECT p.*,u.nickname,u.avatar,u.status AS author_status FROM community_post p JOIN app_user u ON u.id=p.author_id WHERE p.namespace=? AND p.visibility='PUBLIC' AND p.deleted=FALSE ORDER BY p.id DESC LIMIT ? OFFSET ?",ns,size,(long)(page-1)*size);
    return Map.of("items",rows.stream().map(p->view(user,p,false)).toList(),"total",count("SELECT COUNT(*) FROM community_post WHERE namespace=? AND visibility='PUBLIC' AND deleted=FALSE",ns),"page",page,"size",size);
  }
  public List<Map<String,Object>> auditLog(User user,long id){adminDetail(user,id);var rows=db.queryForList("SELECT action,reason,created_at AS at,actor_id FROM community_audit WHERE namespace=? AND post_id=? ORDER BY id DESC LIMIT 50",ns,id);for(var row:rows)row.put("at",instant(row.get("at")));return rows;}
}
