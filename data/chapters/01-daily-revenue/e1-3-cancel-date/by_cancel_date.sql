-- 취소일 기준: 승인은 승인일에 더하고 취소는 취소일에서 뺌
SELECT trade_date, SUM(amount) FROM internal_records GROUP BY trade_date
