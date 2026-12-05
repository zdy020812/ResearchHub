-- Replace a derived collection and its SQL revision together. No private body is cached.
redis.call('DEL', KEYS[1])
local kind = ARGV[1]
if kind == 'S' and #ARGV > 3 then
  for i = 4, #ARGV do redis.call('SADD', KEYS[1], ARGV[i]) end
elseif kind == 'Z' then
  for i = 4, #ARGV, 2 do redis.call('ZADD', KEYS[1], ARGV[i], ARGV[i+1]) end
elseif kind == 'B' then
  for i = 4, #ARGV do redis.call('SETBIT', KEYS[1], ARGV[i], 1) end
elseif kind == 'H' and #ARGV > 3 then
  for i = 4, #ARGV do redis.call('PFADD', KEYS[1], ARGV[i]) end
end
redis.call('EXPIRE', KEYS[1], ARGV[3])
redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
return 1
