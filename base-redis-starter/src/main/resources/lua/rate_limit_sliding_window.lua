-- 原子滑动窗口限流脚本（基于 ZSET 毫秒时间戳）
-- KEYS[1]: 限流键
-- ARGV[1]: 阈值 limit
-- ARGV[2]: 窗口毫秒数 windowMs
-- ARGV[3]: 当前毫秒时间戳 nowMs
-- ARGV[4]: 唯一成员标识 member
-- 返回值: {allowed(1/0), currentCount, retryAfterMs}
local key = KEYS[1]
local limit = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local nowMs = tonumber(ARGV[3])
local member = ARGV[4]
local windowStart = nowMs - windowMs
redis.call('ZREMRANGEBYSCORE', key, '-inf', windowStart)
local count = redis.call('ZCARD', key)
if count >= limit then
    local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
    local retryAfter = windowMs
    if oldest[2] then
        retryAfter = math.max(1, tonumber(oldest[2]) + windowMs - nowMs)
    end
    return {0, count, retryAfter}
end
redis.call('ZADD', key, nowMs, member)
redis.call('PEXPIRE', key, windowMs)
return {1, count + 1, 0}
