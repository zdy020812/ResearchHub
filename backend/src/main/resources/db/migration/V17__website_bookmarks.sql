CREATE TABLE website_bookmark (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 title VARCHAR(80) NOT NULL,
 url VARCHAR(2048) NOT NULL,
 url_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY uk_website_user_url (user_id, url_hash),
 KEY idx_website_user_id (user_id, id)
);
