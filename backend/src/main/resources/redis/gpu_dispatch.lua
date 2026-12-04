local old=redis.call('GET',KEYS[4])
if old then return {'OK',old} end
local slot=redis.call('GET',KEYS[1]);local user=redis.call('GET',KEYS[2])
if slot and slot~=ARGV[1] then return {'SLOT',''} end
if user and user~=ARGV[1] then return {'USER',''} end
redis.call('SET',KEYS[1],ARGV[1],'EX',60)
redis.call('SET',KEYS[2],ARGV[1],'EX',60)
local message=redis.call('XADD',KEYS[3],'*','reservationId',ARGV[1])
redis.call('SET',KEYS[4],message,'EX',604800)
return {'OK',message}
