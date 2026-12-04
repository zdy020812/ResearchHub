-- M3b 只预扣并记录 reservation，不再 XADD；唯一生产者是 Outbox。
for i=1,3 do
  local t=redis.call('TYPE',KEYS[i]).ok
  if t~='none' and t~='string' then return {'INVALID'} end
end
local ttl=tonumber(ARGV[2])
if not ttl or ttl<1 then return {'INVALID'} end
if redis.call('GET',KEYS[2])==ARGV[1] then return {'RESERVED'} end
local remaining=tonumber(redis.call('GET',KEYS[1]))
if not remaining or remaining<0 then return {'MISSING'} end
if remaining==0 then return {'LIMIT'} end
local debit=redis.pcall('DECR',KEYS[1])
if type(debit)=='table' and debit.err then return {'UNAVAILABLE'} end
local saved=redis.pcall('SET',KEYS[2],ARGV[1],'EX',ttl)
if saved.err then redis.pcall('INCR',KEYS[1]); return {'UNAVAILABLE'} end
local idem=redis.pcall('SET',KEYS[3],ARGV[1],'EX',86400)
if idem.err then redis.call('DEL',KEYS[2]); redis.pcall('INCR',KEYS[1]); return {'UNAVAILABLE'} end
return {'RESERVED'}
