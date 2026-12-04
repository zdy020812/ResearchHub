package com.researchhub.gpu;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
@Component @ConditionalOnWebApplication
public class GpuMaintenance {
  private final GpuBookings bookings;private final boolean enabled;
  public GpuMaintenance(GpuBookings bookings,@Value("${app.gpu-maintenance-enabled:true}")boolean enabled){this.bookings=bookings;this.enabled=enabled;}
  @Scheduled(fixedDelay=1000,initialDelay=3000) public void tick(){if(enabled)try{bookings.tick();}catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("GPU reconciliation deferred type={}",e.getClass().getSimpleName());}}
  @Scheduled(fixedDelay=3600000,initialDelay=60000) public void clean(){if(enabled)bookings.db.update("DELETE FROM gpu_sample WHERE namespace=? AND collected_at<?",bookings.ns,bookings.ts(bookings.clock.now().minusSeconds(86400)));}
}
