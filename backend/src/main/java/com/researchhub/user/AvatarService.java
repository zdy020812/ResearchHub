package com.researchhub.user;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import java.io.IOException;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import org.springframework.web.multipart.MultipartFile;

@Service
public class AvatarService {
  private static final Logger log = LoggerFactory.getLogger(AvatarService.class);
  private final UserMapper users;
  private final AvatarStorage storage;
  private final AuthService auth;

  public AvatarService(UserMapper users, AvatarStorage storage, AuthService auth) {
    this.users = users;
    this.storage = storage;
    this.auth = auth;
  }

  @Transactional
  public User upload(User actor, MultipartFile file, String requestId) {
    String key = storage.store(file);
    // 提交失败时只删除本次新文件；旧头像必须等数据库提交成功后才能删除。
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED) cleanup(AvatarStorage.URL_PREFIX + key);
          }
        });
    return replace(actor, AvatarStorage.URL_PREFIX + key, requestId);
  }

  @Transactional
  public User remove(User actor, String requestId) {
    return replace(actor, null, requestId);
  }

  private User replace(User actor, String url, String requestId) {
    // 行锁串行化同一用户的并发更换，防止旧请求清理掉另一请求刚保存的头像。
    User current = users.selectOne(new QueryWrapper<User>().eq("id", actor.id).last("FOR UPDATE"));
    if (current == null
        || current.status != 1
        || !Objects.equals(current.authVersion, actor.authVersion))
      throw new ApiException(401, "SESSION_EXPIRED", "登录已过期，请重新登录");
    String old = current.avatar;
    users.update(null, new UpdateWrapper<User>().eq("id", actor.id).set("avatar", url));
    auth.audit(actor.id, url == null ? "AVATAR_REMOVE" : "AVATAR_UPDATE", actor.id, requestId);
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            cleanup(old);
          }
        });
    return users.selectById(actor.id);
  }

  private void cleanup(String url) {
    if (url == null || !url.startsWith(AvatarStorage.URL_PREFIX)) return;
    try {
      storage.delete(url.substring(AvatarStorage.URL_PREFIX.length()));
    } catch (IOException | ApiException e) {
      log.warn("Avatar cleanup failed; saved profile remains valid");
    }
  }

  public Resource image(String key) {
    // 图片也走登录鉴权，只允许读取当前仍被有效账号引用的头像；旧地址更换后立即失效。
    if (users.selectCount(
            new QueryWrapper<User>().eq("avatar", AvatarStorage.URL_PREFIX + key).eq("status", 1))
        == 0) throw new ApiException(404, "AVATAR_NOT_FOUND", "头像不存在");
    return storage.resource(key);
  }
}
