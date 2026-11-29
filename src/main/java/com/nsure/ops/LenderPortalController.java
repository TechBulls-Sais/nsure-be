package com.nsure.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.credit.LenderInterface;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * NS-IL05-004, lender portal: a signed-in lender user submits the lender's balance and settlement files. They are
 * checked and processed by the system at once (the same lender interface the lender's own system calls), with no staff
 * re-keying; the lender sees each file's receipt and row outcomes.
 */
@RestController
@RequestMapping("/ops/portal/lender-files")
public class LenderPortalController {

    private final PlatformSecurityContext security;
    private final OpsService ops;
    private final LenderInterface lenders;

    public LenderPortalController(PlatformSecurityContext security, OpsService ops, LenderInterface lenders) {
        this.security = security;
        this.ops = ops;
        this.lenders = lenders;
    }

    @GetMapping
    public List<LenderInterface.Receipt> files() {
        return lenders.files(lender());
    }

    @PostMapping
    public ResponseEntity<LenderInterface.Receipt> send(@RequestBody JsonNode body) {
        AppUser user = security.authenticatedUser();
        LenderInterface.Receipt receipt = lenders.receive(lender(), "PORTAL", user.getUsername(), body);
        HttpStatus status = "REJECTED".equals(receipt.status()) ? HttpStatus.UNPROCESSABLE_ENTITY
                : receipt.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(receipt);
    }

    /** The lender this portal login acts for; any other portal is refused. */
    private String lender() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        Map<String, Object> account = ops.partnerAccount(user);
        if (!"LENDER".equals(account.get("portalType"))) {
            throw new NoAuthorizationException("Only a lender's portal login sends lender files.");
        }
        return (String) account.get("scopeRef");
    }
}
