package com.beomsu.becommerce.payment.internal;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;

class PaymentLockImpl implements PaymentLock {

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public void lockForUpdate(Payment payment) {
        entityManager.refresh(payment, LockModeType.PESSIMISTIC_WRITE);
    }
}
