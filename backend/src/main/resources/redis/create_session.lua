-- Hash 和会话索引一并创建；清理已过期成员，索引只保存摘要。
local members = redis.call('SMEMBERS', KEYS[2])
for _, member in ipairs(members) do
    if redis.call('EXISTS', ARGV[7] .. member) == 0 then redis.call('SREM', KEYS[2], member) end
end
redis.call('HSET', KEYS[1], 'userId', ARGV[1], 'role', ARGV[2], 'authVersion', ARGV[3], 'issuedAt', ARGV[4], 'csrf', ARGV[5], 'rememberMe', ARGV[8])
-- 记住登录为 7 天；普通会话为 30 分钟，由服务端传入，前端不能自定义 TTL。
redis.call('EXPIRE', KEYS[1], ARGV[9])
redis.call('SADD', KEYS[2], ARGV[6])
redis.call('EXPIRE', KEYS[2], 604800)
return 1
