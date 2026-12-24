-- KEYS: lease, done, soccer auth block, account cooldown; ARGV: token, slot start, slot end.
local clock = redis.call('TIME')
local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
if now < tonumber(ARGV[2]) or now >= tonumber(ARGV[3]) then return 'EXPIRED' end
if redis.call('EXISTS', KEYS[2]) == 1 then return 'DONE' end
if redis.call('EXISTS', KEYS[3]) == 1 then return 'AUTH_BLOCKED' end
if redis.call('EXISTS', KEYS[4]) == 1 then return 'COOLDOWN' end
if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', tonumber(ARGV[4]) or 10000) then return 'ACQUIRED' end
return 'BUSY'
