CREATE TABLE community_post (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL,
 author_id BIGINT NOT NULL,
 title VARCHAR(160) NOT NULL,
 body MEDIUMTEXT NOT NULL,
 tags_json JSON NOT NULL,
 visibility VARCHAR(10) NOT NULL DEFAULT 'PRIVATE',
 public_consent BOOLEAN NOT NULL DEFAULT FALSE,
 hidden BOOLEAN NOT NULL DEFAULT FALSE,
 moderation_reason VARCHAR(200) NOT NULL DEFAULT '',
 deleted BOOLEAN NOT NULL DEFAULT FALSE,
 revision BIGINT NOT NULL DEFAULT 1,
 publish_seq BIGINT NOT NULL DEFAULT 0,
 published_at DATETIME(6) NULL,
 idempotency_key VARCHAR(80) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 created_at DATETIME(6) NOT NULL,
 updated_at DATETIME(6) NOT NULL,
 UNIQUE KEY uk_community_post_request(namespace,author_id,idempotency_key),
 KEY idx_community_public(namespace,visibility,hidden,deleted,publish_seq),
 KEY idx_community_author(namespace,author_id,id)
);
CREATE TABLE community_publication (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL,
 post_id BIGINT NOT NULL,
 created_at DATETIME(6) NOT NULL,
 KEY idx_community_publication(namespace,post_id)
);
CREATE TABLE community_reaction (
 namespace VARCHAR(120) NOT NULL,
 post_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 kind VARCHAR(10) NOT NULL,
 created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(namespace,post_id,user_id,kind),
 KEY idx_community_reaction_user(namespace,user_id,kind,post_id)
);
CREATE TABLE community_comment (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL,
 post_id BIGINT NOT NULL,
 author_id BIGINT NOT NULL,
 body TEXT NOT NULL,
 deleted BOOLEAN NOT NULL DEFAULT FALSE,
 created_at DATETIME(6) NOT NULL,
 KEY idx_community_comments(namespace,post_id,id)
);
CREATE TABLE community_follow (
 namespace VARCHAR(120) NOT NULL,
 follower_id BIGINT NOT NULL,
 followee_id BIGINT NOT NULL,
 created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(namespace,follower_id,followee_id),
 KEY idx_community_followers(namespace,followee_id,follower_id)
);
CREATE TABLE community_checkin (
 namespace VARCHAR(120) NOT NULL,
 user_id BIGINT NOT NULL,
 day DATE NOT NULL,
 created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(namespace,user_id,day),
 KEY idx_community_checkin_day(namespace,day)
);
CREATE TABLE community_visit (
 namespace VARCHAR(120) NOT NULL,
 day DATE NOT NULL,
 user_id BIGINT NOT NULL,
 created_at DATETIME(6) NOT NULL,
 PRIMARY KEY(namespace,day,user_id)
);
-- Versioned, durable projection work. Redis loss can be rebuilt from SQL facts.
CREATE TABLE community_projection (
 namespace VARCHAR(120) NOT NULL,
 kind VARCHAR(10) NOT NULL,
 subject VARCHAR(80) NOT NULL,
 revision BIGINT NOT NULL DEFAULT 1,
 dirty BOOLEAN NOT NULL DEFAULT TRUE,
 PRIMARY KEY(namespace,kind,subject)
);
CREATE TABLE community_image (
 id CHAR(36) NOT NULL PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL,
 owner_id BIGINT NOT NULL,
 post_id BIGINT NULL,
 created_at DATETIME(6) NOT NULL,
 KEY idx_community_image_post(namespace,post_id),
 KEY idx_community_image_orphan(namespace,created_at)
);
CREATE TABLE community_audit (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 namespace VARCHAR(120) NOT NULL,
 actor_id BIGINT NOT NULL,
 post_id BIGINT NULL,
 action VARCHAR(40) NOT NULL,
 reason VARCHAR(200) NOT NULL DEFAULT '',
 request_id VARCHAR(80) NOT NULL,
 created_at DATETIME(6) NOT NULL,
 KEY idx_community_audit(namespace,post_id,id)
);
