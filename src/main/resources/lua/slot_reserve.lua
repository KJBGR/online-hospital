-- 号源扣减。整段脚本在 Redis 里原子执行 —— 这正是「先 GET 再 DECRBY」能安全的原因，
-- 换成两个命令从客户端发，中间的窗口就足够超卖。
--
-- KEYS[1] 号源库存键，值是该排班剩余号源数
-- ARGV[1] 请求扣减的数量
--
-- 返回：
--   >= 0  扣减成功，值为扣减后的剩余数
--   -1    键不存在（未预热或已过期），调用方转 DB CAS 兜底
--   -2    余量不足，售罄
local stock = redis.call('GET', KEYS[1])
if not stock then
    return -1
end

local want = tonumber(ARGV[1])
local left = tonumber(stock)
if left < want then
    return -2
end

return redis.call('DECRBY', KEYS[1], want)
