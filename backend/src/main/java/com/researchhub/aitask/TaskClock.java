package com.researchhub.aitask;

import java.time.Clock;
import org.springframework.context.annotation.*;

@Configuration
public class TaskClock {
  @Bean("aiTaskClock")
  Clock clock() {
    return Clock.systemUTC();
  }
}
