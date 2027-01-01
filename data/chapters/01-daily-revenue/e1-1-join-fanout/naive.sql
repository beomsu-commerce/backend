-- 부푸는 쿼리: 승인된 주문에 상품 줄과 상태 이력을 붙인 뒤 주문 금액을 합침
SELECT SUM(o.total_amount)
FROM orders o
JOIN internal_records r ON r.order_no = o.order_no AND r.seq = 0
JOIN order_items i ON i.order_id = o.id
JOIN payments p ON p.order_no = o.order_no
JOIN payment_history h ON h.payment_id = p.id
