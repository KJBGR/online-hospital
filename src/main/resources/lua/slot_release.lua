-- 归还号源。带上界，且当键不存在时**不创建**。
--
-- 为什么要上界：回收任务在分布式调度下重跑是常态。若无脑 INCR，
-- 一次重跑就凭空多出号源，而且这种错误不会报错，只会让号越约越多。
--
-- 为什么要「键不存在时不创建」：键不在说明没预热（或已过期被清），
-- 这时 INCR 会从 0 涨到 1，等于用一个错误的基线覆盖真相。
-- 直接返回 -1 交给调用方走 DB，让 B 端数据说话。
--
-- KEYS[1] 号源库存键
-- KEYS[2] 号源总量键（预热时写入，用于卡上界）
-- ARGV[1] 归还数量
--
-- 返回：
--   >= 0  归还后的剩余数
--   -1    键不存在，未归还，转 DB 路径
--   -2    已达上限，未归还（重复回收）
local stock = redis.call('GET', KEYS[1])
if not stock then
    return -1
end

local total = tonumber(redis.call('GET', KEYS[2]) or '-1')
local want = tonumber(ARGV[1])
local after = tonumber(stock) + want

if total >= 0 and after > total then
    return -2
end

return redis.call('INCRBY', KEYS[1], want)
