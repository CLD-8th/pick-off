-- KEYS: lease, done, raw, account rate state, cooldown, lineup receipt.
-- ARGV: token, status, slot end, raw deadline, encoded raw, retain for publication, writer start, slot start, body-free receipt, receipt deadline.
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
local clock = redis.call('TIME')
local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
if now < tonumber(ARGV[8]) then return 0 end
local slotEnd = tonumber(ARGV[3])
local rawUntil = tonumber(ARGV[4])
local save = ARGV[2] ~= 'error'
local doneUntil = slotEnd
if ARGV[2] == 'preview_404' then
    doneUntil = rawUntil
elseif ARGV[6] == '1' then
    doneUntil = save and rawUntil or now + 300000
end
if now >= slotEnd or now >= doneUntil or (save and now >= rawUntil) then
    redis.call('DEL', KEYS[1])
    return 0
end
-- Read the account fence before the first write, so an unreadable fence leaves no partial completion.
local reset = false
if ARGV[2] == 'ok' and redis.call('EXISTS', KEYS[5]) == 0 then
    local fence = redis.call('HGET', KEYS[4], 'until')
    reset = fence and tonumber(ARGV[7]) >= tonumber(fence)
end
if save and ARGV[2] ~= 'preview_404' then redis.call('SET', KEYS[3], ARGV[5], 'PXAT', rawUntil) end
local done = ARGV[2] == 'preview_404' and ARGV[5] or ARGV[2]
redis.call('SET', KEYS[2], done, 'PXAT', doneUntil)
if tonumber(ARGV[10]) > now then
    redis.call('SET', KEYS[6], ARGV[9], 'PXAT', ARGV[10])
end
if reset then redis.call('DEL', KEYS[4]) end
redis.call('DEL', KEYS[1])
return 1
