-- KST 시각(0~23)별로 UTC 날짜와 trade_date 가 다른 행
SELECT HOUR(recorded_at + INTERVAL 9 HOUR) AS kst_hour, COUNT(*), SUM(DATE(recorded_at) <> trade_date)
FROM internal_records
GROUP BY kst_hour
ORDER BY kst_hour
