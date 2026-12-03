-- KEYS：当天剩余额度、用户幂等键、任务 Stream。参数不包含私人输入。
local quotaType = redis.call('TYPE', KEYS[1]).ok
local idemType = redis.call('TYPE', KEYS[2]).ok
local streamType = redis.call('TYPE', KEYS[3]).ok
if (quotaType ~= 'none' and quotaType ~= 'string') or
   (idemType ~= 'none' and idemType ~= 'string') or
   (streamType ~= 'none' and streamType ~= 'stream') then
  return {'INVALID_STATE'}
end
local taskId, limit, used, ttl = ARGV[1], tonumber(ARGV[2]), tonumber(ARGV[3]), tonumber(ARGV[4])
if not limit or limit < 1 or limit > 1000 or not used or used < 0 or not ttl or ttl < 1 then
  return {'INVALID_STATE'}
end
local prior = redis.call('GET', KEYS[2])
if prior then return {'REPLAY', prior} end
local remaining = redis.call('GET', KEYS[1])
-- 关键额度状态丢失后拒绝继续准入，不能把剩余额度默认为每日满额。
if not remaining and used > 0 then return {'MISSING_QUOTA'} end
if remaining then
  if not string.match(remaining, '^%d+$') then return {'INVALID_STATE'} end
  remaining = tonumber(remaining)
  if not remaining or remaining > limit then return {'INVALID_STATE'} end
else remaining = limit end
if remaining < 1 then return {'LIMIT'} end
-- Lua 发生运行时错误不会自动回滚。先校验类型，再用 pcall 撤销已完成的写入。
local message = redis.pcall('XADD', KEYS[3], '*', 'taskId', taskId, 'attempt', '1')
if type(message) == 'table' and message.err then return {'UNAVAILABLE'} end
local identity = redis.pcall('SET', KEYS[2], taskId, 'EX', 86400)
if type(identity) == 'table' and identity.err then
  redis.call('XDEL', KEYS[3], message)
  return {'UNAVAILABLE'}
end
local updated = redis.pcall('SET', KEYS[1], tostring(remaining - 1), 'EX', ttl)
if type(updated) == 'table' and updated.err then
  redis.call('DEL', KEYS[2]); redis.call('XDEL', KEYS[3], message)
  return {'UNAVAILABLE'}
end
return {'ACCEPTED', taskId, message, tostring(remaining - 1)}
