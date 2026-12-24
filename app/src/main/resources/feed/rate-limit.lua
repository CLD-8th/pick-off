-- KEYS: account cooldown, consecutive 429 state, original GET receipt.
-- ARGV: header kind, delay in ms or absolute deadline, elapsed ms since this response arrived.
local clock = redis.call('TIME')
local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
local current = tonumber(redis.call('GET', KEYS[1]) or '0')
local observed = now - tonumber(ARGV[3])
local proposed = tonumber(ARGV[2])
if ARGV[1] == 'delay' then proposed = math.min(253402300799999, observed + proposed) end

if ARGV[1] ~= 'extend' then
    -- After this point even the longest fallback/header for this receipt has expired.
    local keepUntil = math.max(observed + 300000, proposed)
    if now >= keepUntil or redis.call('EXISTS', KEYS[3]) == 1 then return current end
    local count = math.min(6, tonumber(redis.call('HGET', KEYS[2], 'count') or '0') + 1)
    if ARGV[1] == 'fallback' then proposed = observed + math.min(300000, 15000 * 2 ^ (count - 1)) end
    redis.call('SET', KEYS[3], '1', 'PXAT', string.format('%.0f', keepUntil))
    local previous = tonumber(redis.call('HGET', KEYS[2], 'until') or '0')
    redis.call('HSET', KEYS[2], 'count', count, 'until', string.format('%.0f', math.max(previous, current, proposed, observed)))
elseif proposed > now and proposed > current and redis.call('EXISTS', KEYS[2]) == 1 then
    local previous = tonumber(redis.call('HGET', KEYS[2], 'until') or '0')
    redis.call('HSET', KEYS[2], 'until', string.format('%.0f', math.max(previous, proposed)))
end
if proposed > now and proposed > current then
    local deadline = string.format('%.0f', proposed)
    redis.call('SET', KEYS[1], deadline, 'PXAT', deadline)
    return proposed
end
return current
