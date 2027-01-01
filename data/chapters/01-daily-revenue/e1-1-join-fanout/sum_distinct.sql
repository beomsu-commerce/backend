-- SUM(DISTINCT 금액): 금액이 같은 서로 다른 주문이 하나로 합쳐짐
SELECT SUM(DISTINCT o.total_amount)
FROM orders o
JOIN internal_records r ON r.order_no = o.order_no AND r.seq = 0
JOIN order_items i ON i.order_id = o.id
JOIN payments p ON p.order_no = o.order_no
JOIN payment_history h ON h.payment_id = p.id
