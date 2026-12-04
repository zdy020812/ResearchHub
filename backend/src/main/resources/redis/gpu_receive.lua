local pending=redis.call('XPENDING',KEYS[1],ARGV[1],'-','+',1)
if #pending>0 then return redis.call('XCLAIM',KEYS[1],ARGV[1],ARGV[2],0,pending[1][1]) end
local result=redis.call('XREADGROUP','GROUP',ARGV[1],ARGV[2],'COUNT',1,'STREAMS',KEYS[1],'>')
if not result then return {} end
return result[1][2]
