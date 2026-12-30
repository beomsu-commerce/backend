package com.beomsu.becommerce.payment.forcecancel;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;

/** 다른 모듈의 테스트가 강제 취소 서비스를 조립할 때 쓴다. {@link ForceCancelTx} 는 패키지 밖에서 보이지 않는다. */
@TestConfiguration(proxyBeanMethods = false)
@Import({ForceCancelService.class, ForceCancelTx.class})
public class ForceCancelBeans {
}
