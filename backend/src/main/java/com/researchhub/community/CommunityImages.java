package com.researchhub.community;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.imageio.*;
import javax.imageio.stream.ImageInputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.*;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class CommunityImages {
  final CommunityService community;
  final Path root;
  static final long MAX_IMAGE_BYTES=10L*1024*1024;
  // A bounded 2048px re-encoded PNG can be larger than its uploaded JPEG.
  static final long MAX_NORMALIZED_BYTES=20L*1024*1024;
  public CommunityImages(CommunityService community,@Value("${app.community-storage-root:../.data/community}")String root){this.community=community;this.root=Path.of(root).toAbsolutePath().normalize();}
  ApiException invalid(){return new ApiException(400,"BAD_COMMUNITY_IMAGE","请上传10MB以内可解码的 PNG 或 JPEG 图片");}
  public Map<String,String> upload(User user,MultipartFile file){
    if(file==null||file.isEmpty()||file.getSize()>MAX_IMAGE_BYTES)throw invalid();
    byte[] normalized;
    try(ImageInputStream stream=ImageIO.createImageInputStream(file.getInputStream())){
      var readers=ImageIO.getImageReaders(stream);if(!readers.hasNext())throw invalid();ImageReader reader=readers.next();
      try{reader.setInput(stream,true,true);String format=reader.getFormatName().toLowerCase(Locale.ROOT);if(!Set.of("jpeg","jpg","png").contains(format))throw invalid();int width=reader.getWidth(0),height=reader.getHeight(0);if(width<1||height<1)throw invalid();var param=reader.getDefaultReadParam();int step=Math.max(1,(int)Math.ceil(Math.max(width,height)/2048.0));param.setSourceSubsampling(step,step,0,0);BufferedImage image=reader.read(0,param);int w=image.getWidth(),h=image.getHeight();var output=new BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB);Graphics2D graphics=output.createGraphics();try{graphics.drawImage(image,0,0,null);}finally{graphics.dispose();}var bytes=new ByteArrayOutputStream();ImageIO.write(output,"png",bytes);normalized=bytes.toByteArray();if(normalized.length>MAX_NORMALIZED_BYTES)throw invalid();}finally{reader.dispose();}
    }catch(ApiException e){throw e;}catch(IOException|RuntimeException e){throw invalid();}
    String id=UUID.randomUUID().toString();Path target=root.resolve(id+".png");
    try{Files.createDirectories(root);Files.write(target,normalized,StandardOpenOption.CREATE_NEW);
      community.tx.executeWithoutResult(s->{community.actor(user);community.db.update("INSERT INTO community_image(id,namespace,owner_id,created_at) VALUES(?,?,?,?)",id,community.ns,user.id,community.now());});
    }catch(Exception e){try{Files.deleteIfExists(target);}catch(IOException ignored){}if(e instanceof ApiException a)throw a;throw new ApiException(503,"IMAGE_STORAGE_UNAVAILABLE","图片保存暂时失败，请重试");}
    return Map.of("url","/api/community/images/"+id);
  }
  public Resource content(User user,String id){
    if(!id.matches("[a-f0-9-]{36}"))throw community.missing();var rows=community.db.queryForList("SELECT owner_id,post_id FROM community_image WHERE namespace=? AND id=?",community.ns,id);if(rows.isEmpty())throw community.missing();var image=rows.get(0);
    if(image.get("post_id")==null){if(((Number)image.get("owner_id")).longValue()!=user.id)throw community.missing();}else community.readable(user,((Number)image.get("post_id")).longValue());
    Path path=root.resolve(id+".png");if(!Files.isRegularFile(path))throw community.missing();return new FileSystemResource(path);
  }
  public void cleanup(){
    for(var row:community.db.queryForList("SELECT id FROM community_image WHERE namespace=? AND post_id IS NULL AND created_at<? LIMIT 50",community.ns,java.sql.Timestamp.from(community.clock.now().minus(1,ChronoUnit.DAYS)))){
      String id=row.get("id").toString();community.tx.executeWithoutResult(s->{var current=community.db.queryForList("SELECT id FROM community_image WHERE namespace=? AND id=? AND post_id IS NULL AND created_at<? FOR UPDATE",community.ns,id,java.sql.Timestamp.from(community.clock.now().minus(1,ChronoUnit.DAYS)));if(current.isEmpty())return;try{Files.deleteIfExists(root.resolve(id+".png"));community.db.update("DELETE FROM community_image WHERE namespace=? AND id=?",community.ns,id);}catch(IOException ignored){}});
    }
  }
}
