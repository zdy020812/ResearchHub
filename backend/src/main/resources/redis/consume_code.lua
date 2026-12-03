-- 一个验证码最多尝试 5 次；比较和消费原子完成，防止并发重复使用。
local digest = redis.call('GET', KEYS[1])
if not digest then return 0 end
local attempts = redis.call('INCR', KEYS[2])
if attempts == 1 then redis.call('EXPIRE', KEYS[2], 300) end
if attempts > 5 then redis.call('DEL', KEYS[1]); return 0 end
if digest ~= ARGV[1] then
    if attempts == 5 then redis.call('DEL', KEYS[1]) end
    return 0
end
redis.call('DEL', KEYS[1], KEYS[2])
return 1
