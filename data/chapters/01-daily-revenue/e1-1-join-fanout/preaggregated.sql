-- 고친 쿼리: 1:N 쪽을 먼저 주문(결제) 한 행으로 줄인 뒤 붙임
SELECT SUM(o.total_amount)
FROM orders o
JOIN internal_records r ON r.order_no = o.order_no AND r.seq = 0
JOIN (SELECT order_id, COUNT(*) AS item_rows FROM order_items GROUP BY order_id) i ON i.order_id = o.id
JOIN payments p ON p.order_no = o.order_no
JOIN (SELECT payment_id, COUNT(*) AS history_rows FROM payment_history GROUP BY payment_id) h ON h.payment_id = p.id
