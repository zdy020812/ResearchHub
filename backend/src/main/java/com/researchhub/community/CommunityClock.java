package com.researchhub.community;

import java.time.*;
import org.springframework.stereotype.Component;

@Component
public class CommunityClock {
  public Instant now() { return Instant.now(); }
  public LocalDate today() { return now().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate(); }
}
