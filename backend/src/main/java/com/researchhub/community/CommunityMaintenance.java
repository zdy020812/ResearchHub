package com.researchhub.community;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication
public class CommunityMaintenance {
  final CommunityProjection projection;
  final CommunityImages images;
  final boolean enabled;
  public CommunityMaintenance(CommunityProjection projection,CommunityImages images,@Value("${app.community-maintenance-enabled:true}")boolean enabled){this.projection=projection;this.images=images;this.enabled=enabled;}
  @Scheduled(fixedDelay=2000,initialDelay=5000)
  public void reconcile(){if(enabled)try{projection.reconcile();}catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Community projection deferred type={}",e.getClass().getSimpleName());}}
  @Scheduled(fixedDelay=3600000,initialDelay=120000)
  public void cleanup(){if(enabled)images.cleanup();}
}
