-- 模型请求频率与任务次数分离。检查两个窗口后一起计数，避免 INCR/EXPIRE 分开留下无 TTL 的 Key。
for i=1,2 do
 local t=redis.call('TYPE',KEYS[i]).ok
 if t~='none' and t~='string' then return -1 end
 local n=tonumber(redis.call('GET',KEYS[i]) or '0')
 if not n or n>=tonumber(ARGV[i]) then return 0 end
end
for i=1,2 do redis.call('INCR',KEYS[i]);redis.call('EXPIRE',KEYS[i],120) end
return 1
