package com.researchhub.community;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class AttendanceController {
  private final AttendanceService attendance;
  private final AuthService auth;
  public AttendanceController(AttendanceService attendance,AuthService auth){this.attendance=attendance;this.auth=auth;}
  @GetMapping("/api/attendance/me")
  public Map<String,Object> mine(HttpServletRequest request,@RequestParam(required=false)String date,
      @RequestParam(defaultValue="")String before,@RequestParam(defaultValue="20")int size) {
    return attendance.mine(auth.current(request),date,before,size);
  }
  @PostMapping({"/api/attendance/punch","/api/checkins"})
  public Map<String,Object> punch(HttpServletRequest request,@RequestBody AttendanceService.Punch body,
      @RequestHeader(value="Idempotency-Key",required=false)String key) {
    return attendance.punch(auth.current(request),body,key,Objects.toString(request.getAttribute("requestId"),""));
  }
  @GetMapping("/api/admin/attendance")
  public Map<String,Object> list(HttpServletRequest request,@RequestParam(required=false)String date,
      @RequestParam(defaultValue="")String search,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="20")int size) {
    return attendance.administration(auth.admin(request),date,search.strip(),page,size);
  }
  @GetMapping("/api/admin/attendance/members/{id}")
  public Map<String,Object> member(HttpServletRequest request,@PathVariable long id,@RequestParam(required=false)String date,
      @RequestParam(defaultValue="")String before,@RequestParam(defaultValue="20")int size) {
    return attendance.member(auth.admin(request),id,date,before,size);
  }
}
