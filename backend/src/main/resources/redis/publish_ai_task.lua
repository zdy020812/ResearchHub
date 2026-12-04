-- 发布后、标记 SENT 前宕机，重复投递返回原 messageId。
local s=redis.call('TYPE',KEYS[1]).ok
local m=redis.call('TYPE',KEYS[2]).ok
if (s~='none' and s~='stream') or (m~='none' and m~='string') then return redis.error_reply('AI_OUTBOX_WRONGTYPE') end
local previous=redis.call('GET',KEYS[2])
if previous then return previous end
local id=redis.call('XADD',KEYS[1],'*','taskId',ARGV[1],'attempt',ARGV[2],'dispatchVersion',ARGV[3],'eventId',ARGV[4])
redis.call('SET',KEYS[2],id,'EX',1209600)
return id
