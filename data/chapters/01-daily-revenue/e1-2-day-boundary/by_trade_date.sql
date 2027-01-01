-- 영업일(KST)로 자른 하루
SELECT trade_date, COUNT(*), SUM(amount) FROM internal_records GROUP BY trade_date ORDER BY trade_date
