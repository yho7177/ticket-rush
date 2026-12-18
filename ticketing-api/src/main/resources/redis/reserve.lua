-- KEYS[1] = stock:{gradeId}, KEYS[2] = reserved:event:{eventId}
-- ARGV[1] = memberId, ARGV[2] = quantity
-- 1 = 성공, -1 = 매진, -2 = 이미 예매, -3 = 재고 키 없음
local stock = redis.call('GET', KEYS[1])
if not stock then
    return -3
end
if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
    return -2
end
local quantity = tonumber(ARGV[2])
if tonumber(stock) < quantity then
    return -1
end
redis.call('DECRBY', KEYS[1], quantity)
redis.call('SADD', KEYS[2], ARGV[1])
return 1
