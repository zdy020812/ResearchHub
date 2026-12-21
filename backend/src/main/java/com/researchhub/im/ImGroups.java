package com.researchhub.im;

import com.researchhub.common.ApiException;
import com.researchhub.common.ImageNormalizer;
import com.researchhub.user.User;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * 群聊管理服务。群主与普通成员的权限全部由服务端检查。
 * 复用消息中心的会话和成员表，同一会话的管理与发消息通过数据库行锁串行协调。
 */
@Service
public class ImGroups {

  public record Create(String clientKey, String name, String remark, List<Long> memberIds) {}

  public record Edit(String name, String remark, long revision) {}

  public record Invite(List<Long> memberIds) {}

  public record Transfer(long memberId, long revision) {}

  private final JdbcTemplate db;
  private final ImService im;
  private final String namespace;

  public ImGroups(JdbcTemplate db, ImService im, @Value("${app.redis-prefix}") String namespace) {
    this.db = db;
    this.im = im;
    this.namespace = namespace;
  }

  /** 先验证用户仍属于当前群聊，再按需锁定会话与群资料。 */
  private Map<String, Object> group(User user, long id, boolean lock) {
    var conversation = im.conversation(user, id, lock);
    if (!im.isGroup(conversation)) throw im.missing();
    return im.row(
      "SELECT owner_id,revision FROM im_group WHERE conversation_id=?" +
        (lock ? " FOR UPDATE" : ""),
      id
    );
  }

  private void owner(User user, Map<String, Object> group) {
    if (im.number(group, "owner_id") != user.id) throw new ApiException(
      403,
      "GROUP_OWNER_REQUIRED",
      "只有群主可以执行此操作"
    );
  }

  private void revision(Map<String, Object> group, long expected) {
    if (im.number(group, "revision") != expected) throw im.conflict("群资料已更新，请刷新后重试");
  }

  private String name(String input) {
    String value = im.text(input, 80);
    if (value.isEmpty()) throw im.bad("请输入群名称");
    return value;
  }

  /** 被邀请者必须是邀请人的已启用好友，不能通过伪造编号添加任意实验室成员。 */
  private Set<Long> invitees(User inviter, List<Long> input) {
    Set<Long> result = new LinkedHashSet<>();
    if (input == null) return result;
    for (Long id : input) {
      if (id == null || id <= 0 || id.equals(inviter.id)) throw im.bad("邀请成员无效");
      if (
        !im.enabled(im.member(id)) ||
        im
          .pair(inviter, id, false)
          .stream()
          .noneMatch(r -> "FRIENDS".equals(r.get("status")))
      ) throw im.conflict("只能邀请当前好友加入群聊");
      result.add(id);
    }
    return result;
  }

  /** 群聊创建使用客户端键防重。一次事务保存会话、群资料、群主和初始成员。 */
  @Transactional
  public Map<String, Object> create(User creator, Create request) {
    String key = request.clientKey();
    if (key == null || !key.matches("[A-Za-z0-9_-]{8,80}")) throw im.bad("创建标识无效");
    String name = name(request.name());
    String remark = im.text(request.remark(), 500);
    int inserted = db.update(
      "INSERT IGNORE INTO im_conversation(namespace,creator_id,create_key) VALUES(?,?,?)",
      namespace,
      creator.id,
      key
    );
    long id = im.number(
      im.row(
        "SELECT id FROM im_conversation WHERE namespace=? AND creator_id=? AND create_key=? FOR UPDATE",
        namespace,
        creator.id,
        key
      ),
      "id"
    );
    if (inserted == 0) return detail(creator, id);
    Set<Long> users = invitees(creator, request.memberIds());
    db.update(
      "INSERT INTO im_group(conversation_id,owner_id,name,remark) VALUES(?,?,?,?)",
      id,
      creator.id,
      name,
      remark
    );
    db.update(
      "INSERT INTO im_conversation_member(conversation_id,user_id) VALUES(?,?)",
      id,
      creator.id
    );
    for (long member : users)
      db.update(
        "INSERT INTO im_conversation_member(conversation_id,user_id) VALUES(?,?)",
        id,
        member
      );
    im.changed(im.participants(id));
    return detail(creator, id);
  }

  /** 群资料和群成员列表均仅对当前群成员可见。 */
  public Map<String, Object> detail(User user, long id) {
    group(user, id, false);
    var members = db
      .queryForList(
        "SELECT u.id,u.nickname,u.avatar,u.status,g.owner_id FROM im_conversation_member m JOIN app_user u ON u.id=m.user_id JOIN im_group g ON g.conversation_id=m.conversation_id WHERE m.conversation_id=? ORDER BY (u.id=g.owner_id) DESC,m.joined_at,u.id",
        id
      )
      .stream()
      .map(row -> {
        var view = new LinkedHashMap<>(im.person(row));
        view.put("role", im.number(row, "owner_id") == im.number(row, "id") ? "OWNER" : "MEMBER");
        return view;
      })
      .toList();
    var result = new LinkedHashMap<>(im.groupInfo(id));
    result.put("members", members);
    return result;
  }

  /** 群主修改共享群名称与备注；其他成员会通过已有 WebSocket 收到刷新通知。 */
  @Transactional
  public Map<String, Object> edit(User user, long id, Edit request) {
    var group = group(user, id, true);
    owner(user, group);
    revision(group, request.revision());
    db.update(
      "UPDATE im_group SET name=?,remark=?,revision=revision+1 WHERE conversation_id=?",
      name(request.name()),
      im.text(request.remark(), 500),
      id
    );
    im.changed(im.participants(id));
    return detail(user, id);
  }

  /** 头像直接保存小尺寸 PNG 字节到数据库。更新与群资料版本在同一事务内提交。 */
  @Transactional
  public Map<String, Object> avatar(User user, long id, long expected, MultipartFile file) {
    var group = group(user, id, true);
    owner(user, group);
    revision(group, expected);
    byte[] png = ImageNormalizer.normalize(
      file,
      () -> im.bad("请上传10MB以内可解码的 PNG 或 JPEG 图片"),
      512
    );
    db.update("UPDATE im_group SET avatar=?,revision=revision+1 WHERE conversation_id=?", png, id);
    im.changed(im.participants(id));
    return detail(user, id);
  }

  /** 只有当前群成员可以读取群头像，群主头像更新后版本化 URL 自动刷新。 */
  public byte[] avatar(User user, long id) {
    var result = im.row(
      "SELECT g.avatar FROM im_group g JOIN im_conversation c ON c.id=g.conversation_id JOIN im_conversation_member m ON m.conversation_id=c.id WHERE c.namespace=? AND c.id=? AND m.user_id=?",
      namespace,
      id,
      user.id
    );
    byte[] image = (byte[]) result.get("avatar");
    if (image == null) throw im.missing();
    return image;
  }

  /** 所有群成员都可拉自己的好友。新成员只看到加入后的消息，重复邀请不会重置阅读进度。 */
  @Transactional
  public Map<String, Object> invite(User user, long id, Invite request) {
    group(user, id, true);
    Set<Long> invited = invitees(user, request.memberIds());
    if (invited.isEmpty()) throw im.bad("请选择要邀请的好友");
    long seq = im.number(im.conversation(user, id, true), "last_seq");
    for (long member : invited)
      db.update(
        "INSERT IGNORE INTO im_conversation_member(conversation_id,user_id,read_seq,joined_seq) VALUES(?,?,?,?)",
        id,
        member,
        seq,
        seq
      );
    im.changed(im.participants(id));
    return detail(user, id);
  }

  /** 群主才有移除成员的权限。成员行删除立即撤销消息、头像和群资料访问权。 */
  @Transactional
  public Map<String, Object> kick(User user, long id, long memberId) {
    var group = group(user, id, true);
    owner(user, group);
    if (memberId == user.id) throw im.bad("群主不能移除自己，请先转让群主");
    int removed = db.update(
      "DELETE FROM im_conversation_member WHERE conversation_id=? AND user_id=?",
      id,
      memberId
    );
    if (removed > 0) {
      im.changed(im.participants(id));
      im.changed(memberId);
    }
    return detail(user, id);
  }

  /** 普通成员可主动退群；群主需要先转让群主身份，避免出现无人管理的群聊。 */
  @Transactional
  public void leave(User user, long id) {
    var group = group(user, id, true);
    if (im.number(group, "owner_id") == user.id) throw im.conflict("请先转让群主身份再退出群聊");
    db.update(
      "DELETE FROM im_conversation_member WHERE conversation_id=? AND user_id=?",
      id,
      user.id
    );
    im.changed(im.participants(id));
    im.changed(user.id);
  }

  /** 群主可以将管理权限转让给仍在群内且已启用的成员。 */
  @Transactional
  public Map<String, Object> transfer(User user, long id, Transfer request) {
    var group = group(user, id, true);
    owner(user, group);
    revision(group, request.revision());
    if (request.memberId() == user.id) throw im.bad("请选择其他群成员");
    im.row(
      "SELECT user_id FROM im_conversation_member WHERE conversation_id=? AND user_id=?",
      id,
      request.memberId()
    );
    if (!im.enabled(im.member(request.memberId()))) throw im.conflict("请选择已启用的群成员");
    db.update(
      "UPDATE im_group SET owner_id=?,revision=revision+1 WHERE conversation_id=?",
      request.memberId(),
      id
    );
    im.changed(im.participants(id));
    return detail(user, id);
  }
}
