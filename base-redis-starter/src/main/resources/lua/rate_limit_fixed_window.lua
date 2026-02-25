-- 原子固定窗口限流脚本
-- KEYS[1]: 限流键
-- ARGV[1]: 阈值 limit
-- ARGV[2]: 窗口毫秒数 windowMs
-- 返回值: {allowed(1/0), currentCount, pttlMs}
local key = KEYS[1]
local limit = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local current = redis.call('INCR', key)
local pttl = redis.call('PTTL', key)
if current == 1 or pttl < 0 then
    redis.call('PEXPIRE', key, windowMs)
    pttl = windowMs
end
if current > limit then
    return {0, current, pttl}
end
return {1, current, pttl}
