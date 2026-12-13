-- Each token is 1000 units. One millisecond refills perSecond units.
-- Reject the entire request before changing any bucket.
local clock = redis.call('TIME')
local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
local retry = 0
local pending = {}
for i, key in ipairs(KEYS) do
    local capacity = tonumber(ARGV[2*i-1]) * 1000
    local rate = tonumber(ARGV[2*i])
    local state = redis.call('HMGET', key, 'balance', 'at')
    local at = tonumber(state[2]) or now
    local ttl = math.ceil(capacity / rate)
    local elapsed = math.min(ttl, math.max(0, now - at))
    local balance = math.min(capacity, (tonumber(state[1]) or capacity) + elapsed * rate)
    retry = math.max(retry, math.ceil((1000 - balance) / rate))
    pending[i] = {balance - 1000, ttl}
end
if retry > 0 then return retry end
for i, key in ipairs(KEYS) do
    redis.call('HSET', key, 'balance', pending[i][1], 'at', now)
    redis.call('PEXPIRE', key, pending[i][2])
end
return 0
