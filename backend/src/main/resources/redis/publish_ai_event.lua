local t=redis.call('TYPE',KEYS[1]).ok
if t~='none' and t~='stream' then return -1 end
local last=redis.call('XREVRANGE',KEYS[1],'+','-','COUNT',1)
if #last>0 and tonumber(string.match(last[1][1],'^(%d+)'))>=tonumber(ARGV[1]) then return 0 end
redis.call('XADD',KEYS[1],'MAXLEN','=',256,ARGV[1]..'-0','type',ARGV[2],'data',ARGV[3])
redis.call('EXPIRE',KEYS[1],604800)
return 1
