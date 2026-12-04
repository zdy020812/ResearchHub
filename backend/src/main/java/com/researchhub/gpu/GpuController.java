package com.researchhub.gpu;
import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
@RestController
public class GpuController {
  final GpuResources resources;final GpuBookings bookings;final GpuTelemetry telemetry;final AuthService auth;
  public GpuController(GpuResources resources,GpuBookings bookings,GpuTelemetry telemetry,AuthService auth){this.resources=resources;this.bookings=bookings;this.telemetry=telemetry;this.auth=auth;}
  String rid(HttpServletRequest r){return String.valueOf(r.getAttribute("requestId"));}
  public record ServerEdit(String id,String name){}public record DeviceEdit(String serverId,String uuid,Integer index,String model,Integer memoryTotalMiB){}public record Enabled(boolean enabled){}public record Period(Instant from,Instant to){}public record Submit(String slotId,String deviceId,Instant from,Instant to,String purpose){}public record Extension(Instant expectedEnd,Instant to){}public record PeriodEnabled(Instant from,Instant to,boolean enabled){}public record Cancel(String reason){}public record Usage(String status){}public record Scenario(String scenario){}
  @GetMapping("/api/resources/servers") public List<Map<String,Object>> servers(){return resources.servers();}
  @GetMapping("/api/resources/gpus/{id}/slots") public List<Map<String,Object>> slots(@PathVariable String id,@RequestParam LocalDate date){return resources.slots(id,date);}
  @PostMapping("/api/admin/gpu-servers") public Map<String,Boolean> server(HttpServletRequest r,@RequestBody ServerEdit e){resources.createServer(auth.admin(r),e.id(),e.name(),rid(r));return Map.of("ok",true);}
  @PostMapping("/api/admin/gpus") public Map<String,String> device(HttpServletRequest r,@RequestBody DeviceEdit e){return Map.of("id",resources.createDevice(auth.admin(r),e.serverId(),e.uuid(),e.index(),e.model(),e.memoryTotalMiB(),rid(r)));}
  @PostMapping("/api/admin/gpus/{id}/enabled") public Map<String,Boolean> enable(HttpServletRequest r,@PathVariable String id,@RequestBody Enabled e){resources.deviceEnabled(auth.admin(r),id,e.enabled(),rid(r));return Map.of("ok",true);}
  @PostMapping("/api/admin/gpus/{id}/slots") public Map<String,Integer> publish(HttpServletRequest r,@PathVariable String id,@RequestBody Period p){return Map.of("created",resources.publish(auth.admin(r),id,p.from(),p.to(),rid(r)));}
  @PostMapping("/api/admin/gpu-slots/{id}/enabled") public Map<String,Boolean> slot(HttpServletRequest r,@PathVariable String id,@RequestBody Enabled e){resources.toggleSlot(auth.admin(r),id,e.enabled(),rid(r));return Map.of("ok",true);}
  @PostMapping("/api/admin/gpu-scenario") public Map<String,Boolean> scenario(HttpServletRequest r,@RequestBody Scenario e){resources.scenario(auth.admin(r),e.scenario(),rid(r));return Map.of("ok",true);}
  @PostMapping("/api/reservations") public ResponseEntity<?> submit(HttpServletRequest r,@RequestBody Submit body,@RequestHeader(value="Idempotency-Key",required=false)String key){if(body.slotId()!=null){if(body.deviceId()!=null||body.from()!=null||body.to()!=null)throw new com.researchhub.common.ApiException(400,"BAD_REQUEST","预约参数不能混用");return ResponseEntity.status(202).body(bookings.submit(auth.current(r),body.slotId(),key,rid(r)));}return ResponseEntity.status(202).body(bookings.submitRange(auth.current(r),body.deviceId(),body.from(),body.to(),body.purpose(),key,rid(r)));}
  @GetMapping("/api/resources/gpus/{id}/availability") public Map<String,Object> availability(HttpServletRequest r,@PathVariable String id){return resources.availability(auth.current(r),id);}
  @PostMapping("/api/admin/gpus/{id}/period-enabled") public Map<String,Integer> periodEnabled(HttpServletRequest r,@PathVariable String id,@RequestBody PeriodEnabled p){return Map.of("updated",resources.periodEnabled(auth.admin(r),id,p.from(),p.to(),p.enabled(),rid(r)));}
  @PostMapping("/api/reservations/{id}/extend") public Map<String,Object> extend(HttpServletRequest r,@PathVariable String id,@RequestBody Extension e){return bookings.extend(auth.current(r),id,e.expectedEnd(),e.to(),rid(r));}

  @GetMapping("/api/reservations") public List<Map<String,Object>> mine(HttpServletRequest r){return bookings.list(auth.current(r),false);}
  @GetMapping("/api/reservations/{id}") public Map<String,Object> detail(HttpServletRequest r,@PathVariable String id){return bookings.detail(auth.current(r),id);}
  @PostMapping("/api/reservations/{id}/cancel") public Map<String,Boolean> cancel(HttpServletRequest r,@PathVariable String id){bookings.cancel(auth.current(r),id,false,"",rid(r));return Map.of("ok",true);}
  @PostMapping("/api/reservations/{id}/usage") public Map<String,Boolean> usage(HttpServletRequest r,@PathVariable String id,@RequestBody Usage e){bookings.usage(auth.current(r),id,e.status(),rid(r));return Map.of("ok",true);}
  @GetMapping("/api/admin/reservations") public List<Map<String,Object>> all(HttpServletRequest r){return bookings.list(auth.admin(r),true);}
  @PostMapping("/api/admin/reservations/{id}/cancel") public Map<String,Boolean> adminCancel(HttpServletRequest r,@PathVariable String id,@RequestBody Cancel e){bookings.cancel(auth.admin(r),id,true,e.reason(),rid(r));return Map.of("ok",true);}
  @GetMapping("/internal/gpu/mock-config") public List<Map<String,Object>> mockConfig(HttpServletRequest r){telemetry.authorize(r,new byte[0],true);return resources.servers().stream().filter(s->s.get("source").equals("MOCK")).toList();}
}
