-- 计数与首次设置 TTL 必须在同一个脚本中，避免进程中断留下永不过期的限流 Key。
local count = redis.call('INCR', KEYS[1])
if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
return count
