-- 好友使用无方向的规范化成员对，唯一键避免双方同时申请时产生两份关系。
CREATE TABLE im_friend (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL, low_user BIGINT NOT NULL, high_user BIGINT NOT NULL,
 requested_by BIGINT NOT NULL, status VARCHAR(16) NOT NULL,
 request_text VARCHAR(200) NOT NULL DEFAULT '', revision BIGINT NOT NULL DEFAULT 1,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_im_friend_pair(namespace,low_user,high_user),
 KEY idx_im_friend_low(namespace,low_user,status), KEY idx_im_friend_high(namespace,high_user,status),
 CHECK(low_user<high_user), CHECK(status IN ('PENDING','FRIENDS','REJECTED','CANCELLED','REMOVED'))
);
-- 一个好友成员对始终对应同一个私聊；解除后历史仍归原会话成员。
CREATE TABLE im_conversation (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL, friend_id BIGINT NOT NULL,
 last_seq BIGINT NOT NULL DEFAULT 0, updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_im_conversation_friend(friend_id),
 FOREIGN KEY(friend_id) REFERENCES im_friend(id)
);
CREATE TABLE im_conversation_member (
 conversation_id BIGINT NOT NULL, user_id BIGINT NOT NULL,
 read_seq BIGINT NOT NULL DEFAULT 0, pinned BOOLEAN NOT NULL DEFAULT FALSE,
 muted BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY(conversation_id,user_id), KEY idx_im_member_user(user_id,conversation_id),
 FOREIGN KEY(conversation_id) REFERENCES im_conversation(id) ON DELETE CASCADE
);
-- 同一会话里的 seq 单调递增，客户端消息键用于网络失败后的幂等重发。
CREATE TABLE im_message (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 conversation_id BIGINT NOT NULL, seq BIGINT NOT NULL, sender_id BIGINT NOT NULL,
 client_key VARCHAR(80) NOT NULL, kind VARCHAR(16) NOT NULL, body TEXT NOT NULL,
 request_hash CHAR(64) NOT NULL, created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_im_message_seq(conversation_id,seq),
 UNIQUE KEY uk_im_message_client(conversation_id,sender_id,client_key),
 FOREIGN KEY(conversation_id) REFERENCES im_conversation(id) ON DELETE CASCADE,
 CHECK(kind IN ('TEXT','IMAGE','DOCUMENT','POST'))
);
-- 通知在同一 SQL 事务内写入，发布后删除；Redis 推送可以重复，页面按消息 seq 补拉。
CREATE TABLE im_outbox (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL, user_id BIGINT NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY idx_im_outbox_pending(namespace,id)
);
