-- 正常事务回滚时尽力撤销本次准入；进程被强杀后的自动补偿留待 M3b。
if redis.call('TYPE', KEYS[2]).ok ~= 'string' or redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
if redis.call('TYPE', KEYS[1]).ok == 'string' then
  local value = redis.call('GET', KEYS[1])
  if string.match(value, '^%d+$') then redis.call('INCR', KEYS[1]) end
end
redis.call('DEL', KEYS[2])
if redis.call('TYPE', KEYS[3]).ok == 'stream' then redis.call('XDEL', KEYS[3], ARGV[2]) end
return 1
