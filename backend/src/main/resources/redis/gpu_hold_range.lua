for i=1,#KEYS do
 local owner=redis.call('GET',KEYS[i])
 if owner and owner~=ARGV[1] then return 0 end
end
for i=1,#KEYS do redis.call('SET',KEYS[i],ARGV[1],'EX',ARGV[2]) end
return 1
