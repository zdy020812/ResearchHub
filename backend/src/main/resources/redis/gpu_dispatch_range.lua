local count=tonumber(ARGV[2])
local stream=KEYS[count*2+1];local marker=KEYS[count*2+2]
local old=redis.call('GET',marker)
if old then return {'OK',old} end
for i=1,count do
 local slot=redis.call('GET',KEYS[i]);local user=redis.call('GET',KEYS[count+i])
 if slot and slot~=ARGV[1] then return {'SLOT',''} end
 if user and user~=ARGV[1] then return {'USER',''} end
end
for i=1,count*2 do redis.call('SET',KEYS[i],ARGV[1],'EX',60) end
local message=redis.call('XADD',stream,'*','reservationId',ARGV[1])
redis.call('SET',marker,message,'EX',604800)
return {'OK',message}
