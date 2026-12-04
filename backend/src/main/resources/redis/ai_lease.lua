-- 全局/用户槽位一起获取、续期和归还，token 防止旧回调或回滚误删新租约。
for i=1,3 do
  local t=redis.call('TYPE',KEYS[i]).ok
  local wanted=i==3 and 'string' or 'zset'
  if t~='none' and t~=wanted then return -1 end
end
local mode,task,token=ARGV[1],ARGV[2],ARGV[3]
local now,deadline,ttl=tonumber(ARGV[4]),tonumber(ARGV[5]),tonumber(ARGV[6])
if not now or not deadline or not ttl or ttl<1 then return -1 end
local current=redis.call('GET',KEYS[3])
if mode=='RELEASE' then
  if current~=token then return 0 end
  redis.call('DEL',KEYS[3]);redis.call('ZREM',KEYS[1],task);redis.call('ZREM',KEYS[2],task)
  return 1
end
redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now)
redis.call('ZREMRANGEBYSCORE',KEYS[2],'-inf',now)
local global=redis.call('ZSCORE',KEYS[1],task)
local user=redis.call('ZSCORE',KEYS[2],task)
if mode=='RENEW' then
  if current~=token or not global or not user then return 0 end
elseif mode=='ACQUIRE' then
  if global and current~=token then return 0 end
  if not global and (redis.call('ZCARD',KEYS[1])>=tonumber(ARGV[7]) or redis.call('ZCARD',KEYS[2])>=tonumber(ARGV[8])) then return 0 end
else return -1 end
redis.call('SET',KEYS[3],token,'PX',ttl)
redis.call('ZADD',KEYS[1],deadline,task);redis.call('ZADD',KEYS[2],deadline,task)
return 1
