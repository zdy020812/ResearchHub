package com.researchhub.community;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class AttendanceService {
  public record Location(String status,Double latitude,Double longitude,Double accuracyM,
                         String capturedAt,String failureCode,String reason) {}
  public record Punch(String action,long expectedVersion,Long expectedSessionId,
                      Location location,Boolean locationConsent) {}

  private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
  private static final Set<String> FAILURES=Set.of("PERMISSION_DENIED","POSITION_UNAVAILABLE",
      "TIMEOUT","UNSUPPORTED","INSECURE_CONTEXT");
  private final CommunityService community;
  private final CommunityClock clock;

  public AttendanceService(CommunityService community,CommunityClock clock) {
    this.community=community;
    this.clock=clock;
  }
  private ApiException bad(String message) {return new ApiException(400,"BAD_ATTENDANCE",message);}
  private ApiException changed() {return new ApiException(409,"ATTENDANCE_CHANGED","打卡状态已变化，请刷新后按最新状态操作");}
  private Instant now() {return clock.now().truncatedTo(ChronoUnit.MICROS);}
  private Timestamp ts(Instant at) {return Timestamp.from(at);}
  private Instant instant(Object value) {
    if(value==null)return null;
    return value instanceof LocalDateTime time?time.toInstant(ZoneOffset.UTC):((Timestamp)value).toInstant();
  }
  private LocalDate day(String value) {
    LocalDate result;
    try {result=value==null||value.isBlank()?clock.today():LocalDate.parse(value);}
    catch(Exception e){throw bad("日期格式应为 YYYY-MM-DD");}
    if(result.isBefore(LocalDate.of(2020,1,1))||result.isAfter(clock.today()))throw bad("只能查看2020年至今天的打卡记录");
    return result;
  }
  private long state(long userId,boolean lock) {
    community.db.update("INSERT INTO attendance_state(namespace,user_id) VALUES(?,?) ON DUPLICATE KEY UPDATE user_id=user_id",community.ns,userId);
    return community.db.queryForObject("SELECT version FROM attendance_state WHERE namespace=? AND user_id=?"+(lock?" FOR UPDATE":""),Long.class,community.ns,userId);
  }
  private List<Map<String,Object>> active(long userId,boolean lock) {
    return community.db.queryForList("SELECT * FROM attendance_session WHERE namespace=? AND active_user_id=?"+(lock?" FOR UPDATE":""),community.ns,userId);
  }
  private Instant validateLocation(Punch body,Instant at) {
    if(!Boolean.TRUE.equals(body.locationConsent()))throw bad("请确认此次定位或定位失败原因可供本人和管理员查看");
    Location location=body.location();
    if(location==null)throw bad("请获取本次定位，或填写定位失败原因");
    if("AVAILABLE".equals(location.status())) {
      if(location.latitude()==null||!Double.isFinite(location.latitude())||Math.abs(location.latitude())>90
          ||location.longitude()==null||!Double.isFinite(location.longitude())||Math.abs(location.longitude())>180
          ||location.accuracyM()==null||!Double.isFinite(location.accuracyM())||location.accuracyM()<0||location.accuracyM()>10000000)
        throw bad("定位坐标或精度无效，请重新获取");
      Instant captured;
      try {captured=Instant.parse(location.capturedAt());}catch(Exception e){throw bad("定位采样时间无效，请重新获取");}
      if(captured.isBefore(at.minusSeconds(300))||captured.isAfter(at.plusSeconds(60)))throw bad("定位已过期或设备时间有误，请重新获取定位");
      if(location.failureCode()!=null&&!location.failureCode().isBlank()||location.reason()!=null&&!location.reason().isBlank())throw bad("成功定位不应包含失败原因");
      return captured;
    }
    if(!"UNAVAILABLE".equals(location.status())||!FAILURES.contains(Objects.toString(location.failureCode(),""))
        ||location.reason()==null||location.reason().isBlank()||location.reason().strip().length()>160)
      throw bad("定位失败时请填写1至160字原因");
    if(location.latitude()!=null||location.longitude()!=null||location.accuracyM()!=null||location.capturedAt()!=null&&!location.capturedAt().isBlank())
      throw bad("未获得定位时不能填写坐标或定位时间");
    return null;
  }

  public Map<String,Object> punch(User user,Punch body,String key,String request) {
    if(body==null||!Set.of("IN","OUT").contains(Objects.toString(body.action(),""))||body.expectedVersion()<0)throw bad("请选择签到或签退，并提供当前打卡版本");
    if(key==null||!key.matches("[A-Za-z0-9_-]{8,80}"))throw bad("打卡需要有效的请求标识");
    String hash=CommunityProjection.hash(community.stringify(body));
    Map<String,Object> recorded=community.tx.execute(status->{
      community.actor(user);
      var previous=community.db.queryForList("SELECT * FROM attendance_event WHERE namespace=? AND user_id=? AND idempotency_key=?",community.ns,user.id,key);
      if(!previous.isEmpty()) {
        var event=previous.get(0);
        if(!event.get("request_hash").equals(hash))throw new ApiException(409,"IDEMPOTENCY_CONFLICT","同一打卡请求标识不能对应不同内容");
        return Map.<String,Object>of("id",event.get("id"),"sessionId",event.get("session_id"),"action",event.get("action"),"at",instant(event.get("occurred_at")).toString(),"replayed",true);
      }
      long version=state(user.id,true);
      if(version!=body.expectedVersion())throw changed();
      Instant at=now(),captured=validateLocation(body,at);
      var opened=active(user.id,true);
      var last=community.db.queryForList("SELECT occurred_at FROM attendance_event WHERE namespace=? AND user_id=? ORDER BY id DESC LIMIT 1",community.ns,user.id);
      if(!last.isEmpty()&&at.isBefore(instant(last.get(0).get("occurred_at"))))throw new ApiException(503,"ATTENDANCE_CLOCK","服务器时间异常，请稍后重试");
      long sessionId;
      if(body.action().equals("IN")) {
        if(!opened.isEmpty()||body.expectedSessionId()!=null)throw changed();
        sessionId=community.insert("INSERT INTO attendance_session(namespace,user_id,check_in_at) VALUES(?,?,?)",community.ns,user.id,ts(at));
      } else {
        if(opened.isEmpty()||body.expectedSessionId()==null||((Number)opened.get(0).get("id")).longValue()!=body.expectedSessionId())throw changed();
        sessionId=body.expectedSessionId();
        if(at.isBefore(instant(opened.get(0).get("check_in_at"))))throw new ApiException(503,"ATTENDANCE_CLOCK","服务器时间异常，请稍后重试");
        if(community.db.update("UPDATE attendance_session SET check_out_at=? WHERE namespace=? AND id=? AND user_id=? AND check_out_at IS NULL",ts(at),community.ns,sessionId,user.id)!=1)throw changed();
      }
      Location location=body.location();
      long eventId=community.insert("INSERT INTO attendance_event(namespace,user_id,session_id,action,occurred_at,location_status,latitude,longitude,accuracy_m,location_at,failure_code,failure_reason,idempotency_key,request_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
          community.ns,user.id,sessionId,body.action(),ts(at),location.status(),location.latitude(),location.longitude(),location.accuracyM(),captured==null?null:ts(captured),Objects.toString(location.failureCode(),""),Objects.toString(location.reason(),"").strip(),key,hash);
      community.db.update("UPDATE attendance_state SET version=version+1 WHERE namespace=? AND user_id=?",community.ns,user.id);
      LocalDate date=at.atZone(ZONE).toLocalDate();
      int first=community.db.update("INSERT IGNORE INTO community_checkin(namespace,user_id,day,created_at,source) VALUES(?,?,?,?,'ATTENDANCE')",community.ns,user.id,date,ts(at));
      if(first>0)community.projection.touch("SIGN",user.id+"/"+YearMonth.from(date));
      community.audit(user,null,"ATTENDANCE_"+body.action(),"session="+sessionId,request);
      return Map.<String,Object>of("id",eventId,"sessionId",sessionId,"action",body.action(),"at",at.toString(),"replayed",false);
    });
    var result=new LinkedHashMap<>(summary(user.id,null,"",20));
    result.put("recorded",recorded);
    return result;
  }

  private Map<String,Object> event(long userId,long sessionId,String action) {
    var rows=community.db.queryForList("SELECT * FROM attendance_event WHERE namespace=? AND user_id=? AND session_id=? AND action=?",community.ns,userId,sessionId,action);
    if(rows.isEmpty())return null;
    var row=rows.get(0);var location=new LinkedHashMap<String,Object>();
    location.put("status",row.get("location_status"));location.put("latitude",row.get("latitude"));location.put("longitude",row.get("longitude"));location.put("accuracyM",row.get("accuracy_m"));
    location.put("capturedAt",row.get("location_at")==null?null:instant(row.get("location_at")).toString());
    location.put("failureCode",row.get("failure_code"));location.put("reason",row.get("failure_reason"));
    return Map.of("id",row.get("id"),"action",row.get("action"),"at",instant(row.get("occurred_at")).toString(),"location",location);
  }
  private long overlap(Instant in,Instant out,Instant start,Instant end) {
    Instant a=in.isAfter(start)?in:start,b=out.isBefore(end)?out:end;
    return Math.max(0,Duration.between(a,b).toMillis());
  }
  private Map<String,Object> overview(long userId,LocalDate day,Instant at) {
    Instant start=day.atStartOfDay(ZONE).toInstant(),end=day.plusDays(1).atStartOfDay(ZONE).toInstant();
    long version=state(userId,false);at=now();var opened=active(userId,false);
    var result=new LinkedHashMap<String,Object>();
    result.put("day",day.toString());result.put("serverNow",at.toString());result.put("timezone","Asia/Shanghai");
    result.put("periodStart",start.toString());result.put("periodEnd",end.toString());result.put("version",version);
    result.put("state",opened.isEmpty()?"OUT":"IN");result.put("expectedAction",opened.isEmpty()?"IN":"OUT");
    long running=0;
    if(opened.isEmpty())result.put("activeSession",null);
    else {
      var session=opened.get(0);Instant in=instant(session.get("check_in_at"));
      result.put("activeSession",Map.of("id",session.get("id"),"checkInAt",in.toString()));
      running=overlap(in,at,start,end);
    }
    var aggregate=community.db.queryForMap("SELECT COUNT(*) AS segments,COALESCE(SUM(CASE WHEN check_out_at IS NOT NULL THEN GREATEST(0,TIMESTAMPDIFF(MICROSECOND,GREATEST(check_in_at,?),LEAST(check_out_at,?,?))) ELSE 0 END),0) AS micros FROM attendance_session WHERE namespace=? AND user_id=? AND check_in_at<? AND (check_out_at IS NULL OR check_out_at>=?)",ts(start),ts(end),ts(at),community.ns,userId,ts(end),ts(start));
    long completed=((Number)aggregate.get("micros")).longValue()/1000;
    result.put("completedMillis",completed);result.put("runningMillis",running);result.put("totalMillis",completed+running);result.put("sessionCount",aggregate.get("segments"));
    var latest=community.db.queryForList("SELECT session_id,action FROM attendance_event WHERE namespace=? AND user_id=? AND occurred_at>=? AND occurred_at<? ORDER BY id DESC LIMIT 1",community.ns,userId,ts(start),ts(end));
    result.put("latestEvent",latest.isEmpty()?null:event(userId,((Number)latest.get(0).get("session_id")).longValue(),latest.get(0).get("action").toString()));
    result.put("locationPolicy",Map.of("allowUnavailable",true,"reasonRequired",true,"visibility","SELF_AND_ADMIN","coordinateSystem","WGS84"));
    return result;
  }
  private Map<String,Object> summary(long userId,String requested,String before,int size) {
    return community.tx.execute(status->summarySnapshot(userId,requested,before,size));
  }
  private Map<String,Object> summarySnapshot(long userId,String requested,String before,int size) {
    if(size<1||size>50)throw bad("每页可查询1至50段打卡");
    LocalDate date=day(requested);Instant at=now(),start=date.atStartOfDay(ZONE).toInstant(),end=date.plusDays(1).atStartOfDay(ZONE).toInstant();
    long cursor=community.cursor(before);var result=new LinkedHashMap<>(overview(userId,date,at));at=Instant.parse(result.get("serverNow").toString());
    var rows=community.db.queryForList("SELECT * FROM attendance_session WHERE namespace=? AND user_id=? AND id<? AND check_in_at<? AND (check_out_at IS NULL OR check_out_at>=?) ORDER BY id DESC LIMIT ?",community.ns,userId,cursor,ts(end),ts(start),size+1);
    boolean more=rows.size()>size;if(more)rows=rows.subList(0,size);
    var sessions=new ArrayList<Map<String,Object>>();
    for(var row:rows) {
      long id=((Number)row.get("id")).longValue();Instant in=instant(row.get("check_in_at")),out=instant(row.get("check_out_at"));
      var session=new LinkedHashMap<String,Object>();session.put("id",id);session.put("checkIn",event(userId,id,"IN"));session.put("checkOut",out==null?null:event(userId,id,"OUT"));
      session.put("open",out==null);session.put("dayMillis",overlap(in,out==null?at:out,start,end));session.put("fullMillis",Math.max(0,Duration.between(in,out==null?at:out).toMillis()));
      sessions.add(session);
    }
    result.put("sessions",sessions);result.put("nextCursor",more?rows.get(rows.size()-1).get("id").toString():"");
    var legacy=community.db.queryForList("SELECT created_at FROM community_checkin WHERE namespace=? AND user_id=? AND day=? AND source='LEGACY'",community.ns,userId,date);
    result.put("legacyCheckins",legacy.stream().map(row->Map.of("at",instant(row.get("created_at")).toString(),"message","旧版日签到，未记录定位与签退，不计入打卡时长")).toList());
    return result;
  }
  public Map<String,Object> mine(User user,String date,String before,int size) {return summary(user.id,date,before,size);}
  public Map<String,Object> member(User admin,long memberId,String date,String before,int size) {
    community.admin(admin);var identity=identity(memberId);
    var result=new LinkedHashMap<>(summary(memberId,date,before,size));result.put("member",identity);return result;
  }
  private Map<String,Object> identity(long userId) {
    var rows=community.db.queryForList("SELECT id,nickname,email,avatar,status FROM app_user WHERE id=?",userId);
    if(rows.isEmpty())throw new ApiException(404,"MEMBER_NOT_FOUND","成员不存在");
    var row=rows.get(0);row.put("name",Objects.toString(row.get("nickname"),"").isBlank()?row.get("email"):row.get("nickname"));row.remove("nickname");return row;
  }
  public Map<String,Object> administration(User admin,String requested,String search,int page,int size) {
    community.admin(admin);LocalDate date=day(requested);
    if(search==null||search.length()>100||page<1||size<1||size>50)throw bad("成员查询条件无效");
    String where="(?='' OR LOCATE(?,COALESCE(nickname,''))>0 OR LOCATE(?,email)>0)";
    var rows=community.db.queryForList("SELECT id FROM app_user WHERE "+where+" ORDER BY status DESC,id DESC LIMIT ? OFFSET ?",search,search,search,size,(long)(page-1)*size);
    Instant at=now();var items=new ArrayList<Map<String,Object>>();
    for(var row:rows){long id=((Number)row.get("id")).longValue();var item=community.tx.execute(status->new LinkedHashMap<>(overview(id,date,at)));item.put("member",identity(id));items.add(item);}
    return Map.of("items",items,"total",community.count("SELECT COUNT(*) FROM app_user WHERE "+where,search,search,search),"page",page,"size",size,"day",date.toString(),"serverNow",at.toString(),"timezone","Asia/Shanghai");
  }
}
