-- reserve.lua를 되돌린다.
-- KEYS[1] = stock:{gradeId}, KEYS[2] = reserved:event:{eventId}
-- ARGV[1] = memberId, ARGV[2] = quantity, ARGV[3] = '1'이면 Set에서 회원도 제거
redis.call('INCRBY', KEYS[1], tonumber(ARGV[2]))
if ARGV[3] == '1' then
    redis.call('SREM', KEYS[2], ARGV[1])
end
return 1
