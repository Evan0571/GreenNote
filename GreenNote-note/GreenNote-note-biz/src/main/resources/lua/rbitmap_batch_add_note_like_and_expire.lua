-- A write or a more recent fill invalidates this snapshot.
if redis.call("GET", KEYS[2]) ~= ARGV[1] then
    return -1
end
redis.call("DEL", KEYS[2])
for i = 2, #ARGV - 1 do
    redis.call("R64.SETBIT", KEYS[1], ARGV[i], 1)
end
redis.call("EXPIRE", KEYS[1], ARGV[#ARGV])
return 0
