-- 只有会话仍存在才续期，避免撤销会话与续期竞争时重建旧登录状态。
if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
redis.call('EXPIRE', KEYS[1], ARGV[1])
redis.call('EXPIRE', KEYS[2], 604800)
local members = redis.call('SMEMBERS', KEYS[2])
for _, member in ipairs(members) do
    if redis.call('EXISTS', ARGV[2] .. member) == 0 then redis.call('SREM', KEYS[2], member) end
end
return 1
