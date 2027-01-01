-- UTC 날짜로 자른 하루(승인과 취소 기록 전부, 금액은 합)
SELECT DATE(recorded_at) AS day, COUNT(*), SUM(amount) FROM internal_records GROUP BY day ORDER BY day
