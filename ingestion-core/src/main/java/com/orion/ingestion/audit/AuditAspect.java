package com.orion.ingestion.audit;

import com.orion.ingestion.audit.service.AsyncAuditService;
import com.orion.ingestion.auth.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Aspect
@Component
@RequiredArgsConstructor
public class AuditAspect {

    private final AsyncAuditService asyncAuditService;

    @Around("@annotation(com.orion.ingestion.audit.Auditable)")
    public Object auditMethod(ProceedingJoinPoint joinPoint) throws Throwable {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String principal = (auth != null) ? auth.getName() : "anonymous";
        String action = joinPoint.getSignature().toShortString();

        HttpServletRequest req = null;
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            req = sra.getRequest();
        }
        String ip = ClientIpResolver.resolve(req); // Bug 17 fix: ClientIpResolver
        String target = (req != null) ? req.getRequestURI() : joinPoint.getTarget().toString();

        try {
            Object result = joinPoint.proceed();
            asyncAuditService.recordAuditAsync(principal, action, truncate(target, 200), "SUCCESS", ip);
            return result;
        } catch (Throwable t) {
            // truncation: ένα σφάλμα στο audit insert δεν καλύπτει ποτέ το πραγματικό runtime exception
            asyncAuditService.recordAuditAsync(principal, action, truncate(target, 200), truncate("FAILURE: " + t.getMessage(), 490), ip);
            throw t;
        }
    }

    private static String truncate(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) : s;
    }
}
