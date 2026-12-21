-- 通话模式记录本次是否涉及视频；屏幕共享标志供结束后的聊天记录使用。
-- 默认值使已有语音通话及历史消息能够继续正常读取。
ALTER TABLE im_voice_call
 ADD COLUMN media_mode VARCHAR(8) NOT NULL DEFAULT 'AUDIO',
 ADD COLUMN screen_shared BOOLEAN NOT NULL DEFAULT FALSE,
 ADD CONSTRAINT im_voice_media_mode_chk CHECK(media_mode IN ('AUDIO','VIDEO'));

-- 每位参与者独立控制摄像头和屏幕，服务端只同步开关状态，不保存媒体内容。
ALTER TABLE im_voice_member
 ADD COLUMN camera_enabled BOOLEAN NOT NULL DEFAULT FALSE,
 ADD COLUMN screen_sharing BOOLEAN NOT NULL DEFAULT FALSE;
