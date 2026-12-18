-- 부하 테스트 기초 데이터: 기획사 1개(id 1), 회원 1만 명(id 1~10000).
-- run-strategies.ps1이 비운 ticket_load DB에 넣는다. 공연·등급은 k6 setup()이 API로 만든다(Redis 재고 적재 포함).
INSERT INTO organizer (id, name, platform_fee_rate, created_at)
VALUES (1, 'load-test organizer', 0.0500, NOW(6));

SET SESSION cte_max_recursion_depth = 10000;
INSERT INTO member (id, email, name, created_at)
WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
SELECT n, CONCAT('load-', n, '@ticket-rush.test'), CONCAT('member-', n), NOW(6) FROM seq;

SELECT COUNT(*) AS members FROM member;
