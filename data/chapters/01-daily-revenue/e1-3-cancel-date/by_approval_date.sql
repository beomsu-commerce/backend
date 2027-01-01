-- 승인일 기준: 승인과 그 주문의 취소를 모두 승인일에 둠
SELECT a.trade_date, SUM(r.amount)
FROM internal_records a
JOIN internal_records r ON r.order_no = a.order_no
WHERE a.seq = 0
GROUP BY a.trade_date
