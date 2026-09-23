-- 令牌桶限流。整段在 Redis 里原子执行。
--
-- 为什么非用 Lua 不可：读令牌数 → 按时间补 → 判断够不够 → 写回，这四步之间只要有
-- 一步落到客户端做，两个并发请求就会双双读到同一个旧令牌数，双双判定放行。
-- 那不是「限得松一点」，是限流在高并发下**恰好在最需要它的时刻失效**。
--
-- KEYS[1] 桶键（hash：tokens / ts）
-- ARGV[1] capacity         桶容量，也是允许的瞬时突发上限
-- ARGV[2] refillPerSecond  每秒补充的令牌数（可为小数）
-- ARGV[3] now              调用方给的当前毫秒时间戳
-- ARGV[4] cost             本次消耗的令牌数，通常为 1
--
-- 返回 {allowed, remaining, retryAfterMs}
--   allowed      1 放行，0 拒绝
--   remaining    本次扣减后剩余的整令牌数（仅供展示，判断一律以 allowed 为准）
--   retryAfterMs 被拒时，还要等多少毫秒才有下一个令牌；放行时为 0

local capacity = tonumber(ARGV[1])
local rate = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local cost = tonumber(ARGV[4])

-- 参数非法时直接拒绝而不是放行：注解写错（比如 rate=0）应该立刻暴露，
-- 而不是让限流静默退化成「永远放行」—— 那种失效没有任何迹象。
if capacity == nil or rate == nil or now == nil or cost == nil
        or capacity <= 0 or rate <= 0 or cost <= 0 then
    return {0, 0, 0}
end

local tokens = tonumber(redis.call('HGET', KEYS[1], 'tokens'))
local ts = tonumber(redis.call('HGET', KEYS[1], 'ts'))

if tokens == nil then
    -- 新桶从满的开始 —— 允许一次突发，这也是令牌桶相对漏桶的意义所在
    tokens = capacity
    ts = now
end

local elapsed = now - ts
if elapsed < 0 then
    -- 时钟回拨（NTP 校时、换机器）。按 0 算而不是按负数算：
    -- 负数会把令牌扣掉，等于凭空惩罚一批请求；按 0 算最坏也只是这一轮不补充。
    elapsed = 0
end

tokens = math.min(capacity, tokens + elapsed * rate / 1000)

local allowed = 0
local retryAfterMs = 0

if tokens >= cost then
    tokens = tokens - cost
    allowed = 1
else
    -- 还要等多久才攒够 cost 个令牌
    retryAfterMs = math.ceil((cost - tokens) * 1000 / rate)
end

redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', now)

-- TTL = 从空桶回满所需时间的 2 倍。
-- 不能更短：桶在「空且闲置」时被删掉，下次请求会拿到一个满桶，等于白送一次突发。
-- 也不必更长：回满之后这个键就等价于不存在，留着只是占内存。
local ttlSeconds = math.ceil(capacity * 2 / rate)
if ttlSeconds < 1 then
    ttlSeconds = 1
end
redis.call('PEXPIRE', KEYS[1], ttlSeconds * 1000)

return {allowed, math.floor(tokens), retryAfterMs}
