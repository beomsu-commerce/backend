package com.beomsu.becommerce.order.web;

import com.beomsu.becommerce.order.internal.CustomerCancelAdminService;
import com.beomsu.becommerce.order.internal.CustomerCancelStatus;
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
 * 마치지 못한 고객 취소의 목록, 사람의 확정과 마감(ADR-098, ADR-099).
 *
 * <p>인가는 {@code SecurityConfig}에서 {@code /api/v1/admin/**}에 ROLE_ADMIN을 요구해 강제한다. 마감한 관리자는 인증
 * 정보에서 가져온다. 사유는 행에만 남기고 감사 로그에는 적지 않는다.
 */
@RestController
@RequestMapping("/api/v1/admin/customer-cancels")
@RequiredArgsConstructor
class CustomerCancelAdminController {

    private static final Logger audit = LoggerFactory.getLogger("AUDIT");

    private final CustomerCancelAdminService service;

    @GetMapping
    Page<CustomerCancelAdminService.CustomerCancelView> list(
            @RequestParam(defaultValue = "SETTLING") CustomerCancelStatus status,
            @PageableDefault(size = 20, sort = "id", direction = Sort.Direction.ASC) Pageable pageable) {
        return service.list(status, pageable);
    }

    @PostMapping("/{id}/close")
    CustomerCancelAdminService.CustomerCancelView close(@PathVariable long id, @RequestBody CloseBody body,
                                                        Principal caller) {
        String who = caller.getName();
        audit.info("고객 취소 마감 요청 by={} cancelId={}", who, id);
        try {
            CustomerCancelAdminService.CustomerCancelView result = service.close(id, body.reason(), who);
            audit.info("고객 취소 마감 결과 by={} cancelId={} status={}", who, id, result.status());
            return result;
        } catch (DomainException e) {
            audit.info("고객 취소 마감 결과 by={} cancelId={} code={}", who, id, e.code());
            throw e;
        }
    }

    @PostMapping("/{id}/resolve")
    CustomerCancelAdminService.CustomerCancelView resolve(@PathVariable long id, @RequestBody ResolveBody body,
                                                          Principal caller) {
        String who = caller.getName();
        audit.info("고객 취소 확정 요청 by={} cancelId={} decision={}", who, id, body.decision());
        try {
            CustomerCancelAdminService.CustomerCancelView result = service.resolve(id, body.decision(), body.reason(),
                    body.pgTransactionKey(), body.confirmedPgBalance(), who);
            audit.info("고객 취소 확정 결과 by={} cancelId={} status={}", who, id, result.status());
            return result;
        } catch (DomainException e) {
            audit.info("고객 취소 확정 결과 by={} cancelId={} code={}", who, id, e.code());
            throw e;
        }
    }

    record CloseBody(String reason) {
    }

    record ResolveBody(CustomerCancelAdminService.Decision decision, String reason, String pgTransactionKey,
                       Long confirmedPgBalance) {
    }
}
