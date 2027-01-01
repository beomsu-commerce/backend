-- 현재 잔액 기준: 결제의 남은 금액을 승인일(KST)에 둠
SELECT DATE(approved_at + INTERVAL 9 HOUR) AS day, SUM(balance_amount)
FROM payments
WHERE approved_at IS NOT NULL
GROUP BY day
