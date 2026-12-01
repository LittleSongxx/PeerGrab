-- 单任务热点限流：跨 API 副本共享的令牌桶。
-- KEYS[1] = peergrab:rl:v1:errand:{errandId}
-- ARGV[1] = permits per second（可小数），ARGV[2] = burst（桶容量）
-- 返回 {allowed(0/1), retryAfterMs, remainingTokens}
local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local rate = tonumber(ARGV[1]) / 1000.0
local burst = tonumber(ARGV[2])
if rate <= 0 or burst < 1 then
    return {0, 1000, 0}
end
local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(data[1])
local ts = tonumber(data[2])
if tokens == nil then tokens = burst end
if ts == nil then ts = nowMs end
local elapsed = nowMs - ts
if elapsed < 0 then elapsed = 0 end
tokens = math.min(burst, tokens + elapsed * rate)
local allowed = 0
local retryAfter = 1
if tokens >= 1 then
    tokens = tokens - 1
    allowed = 1
else
    retryAfter = math.ceil((1 - tokens) / rate)
    if retryAfter < 1 then retryAfter = 1 end
end
redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', nowMs)
redis.call('PEXPIRE', KEYS[1], math.ceil(burst / rate) + 5000)
return {allowed, retryAfter, math.floor(tokens)}