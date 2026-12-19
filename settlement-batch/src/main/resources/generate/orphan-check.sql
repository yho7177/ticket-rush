-- 고아 행 검사(5단계). dataGenerationJob은 FK 검사를 끄고 쓰므로(ADR 0022) FK가 하던 일을 여기서 확인한다.
-- 한 행, 열마다 FK 하나. 모두 0이어야 한다. orphanCheckStep이 실행하고, 직접 실행해도 된다.
SELECT
  (SELECT COUNT(*) FROM event e LEFT JOIN organizer o ON o.id = e.organizer_id WHERE o.id IS NULL)            AS event_organizer,
  (SELECT COUNT(*) FROM ticket_grade g LEFT JOIN event e ON e.id = g.event_id WHERE e.id IS NULL)             AS grade_event,
  (SELECT COUNT(*) FROM reservation r LEFT JOIN event e ON e.id = r.event_id WHERE e.id IS NULL)              AS reservation_event,
  (SELECT COUNT(*) FROM reservation r LEFT JOIN ticket_grade g ON g.id = r.ticket_grade_id WHERE g.id IS NULL) AS reservation_grade,
  (SELECT COUNT(*) FROM reservation r LEFT JOIN member m ON m.id = r.member_id WHERE m.id IS NULL)            AS reservation_member,
  (SELECT COUNT(*) FROM reservation r JOIN ticket_grade g ON g.id = r.ticket_grade_id WHERE g.event_id <> r.event_id) AS reservation_grade_other_event,
  (SELECT COUNT(*) FROM payment p LEFT JOIN reservation r ON r.id = p.reservation_id WHERE r.id IS NULL)      AS payment_reservation,
  (SELECT COUNT(*) FROM refund f LEFT JOIN payment p ON p.id = f.payment_id WHERE p.id IS NULL)               AS refund_payment
