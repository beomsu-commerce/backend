package com.beomsu.becommerce.order.web;

import com.beomsu.becommerce.order.internal.StockCheckService;
import com.beomsu.becommerce.order.internal.StockCheckStatus;
import com.beomsu.becommerce.shared.DomainException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;

/**
 * 재고를 되돌리지 않고 닫은 주문의 확인 목록(ADR-097).
 *
 * <p>인가는 {@code SecurityConfig}에서 {@code /api/v1/admin/**}에 ROLE_ADMIN을 요구해 강제한다.
 * 결정한 관리자는 인증 정보에서 가져온다.
 */
@RestController
@RequestMapping("/api/v1/admin/stock-checks")
@RequiredArgsConstructor
class StockCheckAdminController {

    private static final Logger audit = LoggerFactory.getLogger("AUDIT");

    private final StockCheckService service;

    @GetMapping
    Page<StockCheckService.StockCheckView> list(
            @RequestParam(defaultValue = "PENDING") StockCheckStatus status,
            @PageableDefault(size = 20, sort = "id", direction = Sort.Direction.DESC) Pageable pageable) {
        return service.list(status, pageable);
    }

    @PostMapping("/{id}/decide")
    StockCheckService.DecisionResult decide(@PathVariable long id, @RequestBody DecisionBody body, Principal caller) {
        String who = caller.getName();
        audit.info("재고 확인 결정 요청 by={} stockCheckId={} decision={}", who, id, loggable(body.decision()));
        try {
            StockCheckService.DecisionResult result = service.decide(id, body.decision(), who);
            audit.info("재고 확인 결정 결과 by={} stockCheckId={} status={} restored={}",
                    who, id, result.status(), result.restored());
            return result;
        } catch (DomainException e) {
            audit.info("재고 확인 결정 결과 by={} stockCheckId={} code={}", who, id, e.code());
            throw e;
        }
    }

    /** 감사 로그에는 검사한 값만 남긴다. */
    private static String loggable(String decision) {
        return "RESTORED".equals(decision) || "NOT_RETURNED".equals(decision) ? decision : "INVALID";
    }

    record DecisionBody(String decision) {
    }
}
