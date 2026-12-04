package com.researchhub.gpu;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class GpuTelemetryController {
  private final GpuTelemetry telemetry;
  public GpuTelemetryController(GpuTelemetry telemetry){this.telemetry=telemetry;}
  @PostMapping("/internal/gpu/telemetry") public Map<String,Boolean> upload(HttpServletRequest request,@RequestBody byte[] body){telemetry.accept(request,body,false);return Map.of("ok",true);}
  @PostMapping("/internal/gpu/mock-telemetry") public Map<String,Boolean> mock(HttpServletRequest request,@RequestBody byte[] body){telemetry.accept(request,body,true);return Map.of("ok",true);}
  @GetMapping("/api/resources/gpus/{id}/history") public List<Map<String,Object>> history(@PathVariable String id){return telemetry.history(id,120);}
  @GetMapping("/api/resources/gpus") public List<Map<String,Object>> latest(){return telemetry.latest();}
}
