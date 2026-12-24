-- Require enough time for one complete HTTP attempt in both the lease and the slot.
-- Return 2 when the caller still owns the request but cannot fit another attempt.
local clock = redis.call('TIME')
local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
local budget = tonumber(ARGV[4])
if now < tonumber(ARGV[2]) or now >= tonumber(ARGV[3]) then return 0 end
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
if redis.call('EXISTS', KEYS[2], KEYS[3], KEYS[4]) > 0 then return 0 end
if now + budget >= tonumber(ARGV[3]) or redis.call('PTTL', KEYS[1]) <= budget then return 2 end
return 1
