"""부하 생성기가 던지는 문장만 알아듣는 메모리 대역. 쓰기 문장과 값을 순서대로 남긴다."""


class FakeDb:
    def __init__(self):
        self.log, self.payments, self.products = [], {}, {}
        self.sellers, self.orders, self.commits = 1, 0, 0

    def cursor(self):
        return FakeCursor(self)

    def commit(self):
        self.commits += 1


class FakeCursor:
    def __init__(self, db):
        self.db, self.rows, self.lastrowid, self.rowcount = db, [], None, 0

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def fetchone(self):
        return self.rows[0]

    def fetchall(self):
        return self.rows

    def execute(self, sql, params=None):
        db = self.db
        if sql.startswith("SELECT"):
            if "COUNT(*) FROM sellers" in sql:
                self.rows = [(db.sellers,)]
            elif "COUNT(*) FROM orders" in sql:
                self.rows = [(db.orders,)]
            elif "COUNT(*) FROM products" in sql:
                self.rows = [(len(db.products),)]
            elif "FROM products" in sql:
                self.rows = list(db.products.values())
            elif sql.startswith("SELECT order_no, amount, status"):
                p = db.payments[params[0]]
                self.rows = [(p["order_no"], p["amount"], p["status"])]
            elif sql.startswith("SELECT order_no, balance_amount"):
                p = db.payments[params[0]]
                self.rows = [(p["order_no"], p["balance"], p["cancels"], p["status"])]
            elif "FROM settlement_items si" in sql:
                self.rows = []
            else:
                raise AssertionError(sql)
            return
        db.log.append((sql, params))
        if sql.startswith("INSERT INTO sellers"):
            db.sellers += 1
        elif sql.startswith("INSERT INTO products"):
            db.products[params[0]] = (params[0], params[1], params[2])
        elif sql.startswith("INSERT INTO orders"):
            db.orders += 1
            self.lastrowid = db.orders
        elif sql.startswith("INSERT INTO payments"):
            self.lastrowid = len(db.payments) + 1
            db.payments[self.lastrowid] = {"order_no": params[0], "amount": params[2], "balance": params[3],
                                           "cancels": 0, "status": "IN_PROGRESS"}
        elif sql.startswith("UPDATE payments SET status='UNKNOWN'"):
            db.payments[params[0]]["status"] = "UNKNOWN"
        elif sql.startswith("UPDATE payments SET status='DONE'"):
            db.payments[params[1]]["status"] = "DONE"
        elif sql.startswith("UPDATE payments SET status='ABORTED'"):
            db.payments[params[0]]["status"] = "ABORTED"
        elif sql.startswith("UPDATE payments SET balance_amount"):
            db.payments[params[3]].update(balance=params[0], cancels=params[1], status=params[2])
