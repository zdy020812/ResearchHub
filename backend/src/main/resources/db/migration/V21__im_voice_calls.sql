-- 一个会话同一时刻只能有一个进行中的语音通话，结束后的记录允许保留。
CREATE TABLE im_voice_call (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 conversation_id BIGINT NOT NULL,
 initiator_id BIGINT NOT NULL,
 status VARCHAR(12) NOT NULL DEFAULT 'OPEN',
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 ring_until DATETIME(6) NOT NULL,
 connected_at DATETIME(6) NULL,
 ended_at DATETIME(6) NULL,
 active_conversation BIGINT GENERATED ALWAYS AS (CASE WHEN status='OPEN' THEN conversation_id ELSE NULL END) STORED,
 UNIQUE KEY uk_im_voice_active(active_conversation),
 KEY idx_im_voice_open(status,conversation_id),
 -- MySQL 禁止对存储生成列依赖的外键启用级联删除，先清理通话再删除会话。
 FOREIGN KEY(conversation_id) REFERENCES im_conversation(id),
 CHECK(status IN ('OPEN','ENDED'))
);

-- 成员在每次通话中的加入状态及浏览器实例标识；一个账号只能同时加入一场通话。
CREATE TABLE im_voice_member (
 call_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 state VARCHAR(12) NOT NULL,
 client_id VARCHAR(80) NULL,
 heartbeat_at DATETIME(6) NULL,
 active_user BIGINT GENERATED ALWAYS AS (CASE WHEN state='JOINED' THEN user_id ELSE NULL END) STORED,
 PRIMARY KEY(call_id,user_id),
 UNIQUE KEY uk_im_voice_active_user(active_user),
 FOREIGN KEY(call_id) REFERENCES im_voice_call(id) ON DELETE CASCADE,
 CHECK(state IN ('INVITED','JOINED','DECLINED','LEFT'))
);

-- 仅保存建立 WebRTC 连接所需的临时信令，语音数据不经过数据库。
CREATE TABLE im_voice_signal (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 call_id BIGINT NOT NULL,
 from_user BIGINT NOT NULL,
 from_client VARCHAR(80) NOT NULL,
 to_user BIGINT NOT NULL,
 to_client VARCHAR(80) NOT NULL,
 kind VARCHAR(12) NOT NULL,
 payload MEDIUMTEXT NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 KEY idx_im_voice_signal_recipient(to_user,to_client,id),
 FOREIGN KEY(call_id) REFERENCES im_voice_call(id) ON DELETE CASCADE,
 CHECK(kind IN ('OFFER','ANSWER','ICE'))
);
