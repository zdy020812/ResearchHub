package com.researchhub.gpu;
import java.time.Instant;
import org.springframework.stereotype.Component;
@Component
public class GpuClock { public Instant now(){return Instant.now();} }
