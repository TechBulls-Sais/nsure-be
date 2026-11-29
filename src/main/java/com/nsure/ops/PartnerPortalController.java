package com.nsure.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.portfolio.PortfolioService;
import com.nsure.portfolio.PortfolioViews;
import com.nsure.security.service.PlatformSecurityContext;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Partner workspaces (spec 04): structured submissions and the agent's quote, and staff processing of a submission
 * through its owning module.
 */
@RestController
public class PartnerPortalController {

    private final PartnerSubmissions submissions;
    private final OpsService ops;
    private final PortfolioService portfolio;
    private final PlatformSecurityContext security;

    private final com.nsure.group.CensusService census;

    public PartnerPortalController(PartnerSubmissions submissions, OpsService ops, PortfolioService portfolio,
            PlatformSecurityContext security, com.nsure.group.CensusService census) {
        this.census = census;
        this.submissions = submissions;
        this.ops = ops;
        this.portfolio = portfolio;
        this.security = security;
    }

    @PostMapping("/ops/portal/submissions")
    public Map<String, Object> submit(@RequestBody JsonNode body) {
        return submissions.submit(body);
    }

    /** An agent prices cover for a client in its book with the real rating service (no record is created). */
    @PostMapping("/ops/portal/quote")
    public PortfolioViews.QuoteView quote(@RequestBody JsonNode body) {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        Map<String, Object> account = ops.partnerAccount(user);
        if (!"AGENT".equals(account.get("portalType"))) {
            throw new com.nsure.security.exception.NoAuthorizationException("Quotes are for agent and broker logins.");
        }
        submissions.requireClientOf((String) account.get("scopeRef"), body == null || !body.hasNonNull("customerRef")
                ? null : body.get("customerRef").asText());
        // NS-IL01-001 / NS-SH06-001: an agent's quote is held to its own sales authority (status, appointment, the
        // agreement's products and any channel it states), whatever code the request names.
        com.fasterxml.jackson.databind.node.ObjectNode scoped = body != null && body.isObject()
                ? ((com.fasterxml.jackson.databind.node.ObjectNode) body).deepCopy()
                : com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        scoped.put("intermediaryCode", (String) account.get("scopeRef"));
        return portfolio.quote(scoped);
    }

    /** §04-AGENT-BROKER: an agent uploads a file for an evidence request on an application in their book. */
    @PostMapping("/ops/portal/applications/{ref}/evidence")
    public Map<String, Object> uploadEvidence(@PathVariable String ref, @RequestParam long evidenceId,
            @RequestParam MultipartFile file) {
        return ops.uploadApplicationEvidence(ref, evidenceId, file);
    }

    /** NS-UX-002: an employer downloads the results file of a census batch of its own scheme. */
    @org.springframework.web.bind.annotation.GetMapping("/ops/portal/census-batches/{ref}/results.csv")
    public org.springframework.http.ResponseEntity<byte[]> censusResults(@PathVariable String ref) {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        Map<String, Object> account = ops.partnerAccount(user);
        if (!"EMPLOYER".equals(account.get("portalType"))) {
            throw new com.nsure.common.exception.NotFoundException("Census batch " + ref + " not found");
        }
        byte[] file = census.resultsFileForScheme(ref, (String) account.get("scopeRef"))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment()
                                .filename("census-" + ref + "-results.csv").build().toString())
                .contentType(new org.springframework.http.MediaType("text", "csv",
                        java.nio.charset.StandardCharsets.UTF_8))
                .body(file);
    }

    // ── WS-LENDER: borrower certificates and the cover schedule, scoped to the lender the login is tied to ─────────

    private com.nsure.grouplife.LenderDocuments lenderDocuments;

    @org.springframework.beans.factory.annotation.Autowired
    void lenderDocuments(com.nsure.grouplife.LenderDocuments lenderDocuments) {
        this.lenderDocuments = lenderDocuments;
    }

    /** The lender login's own lender; any other portal login gets 404, as if there were nothing. */
    private String lenderScope(String what) {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        Map<String, Object> account = ops.partnerAccount(user);
        if (!"LENDER".equals(account.get("portalType"))) {
            throw new com.nsure.common.exception.NotFoundException(what + " not found");
        }
        return (String) account.get("scopeRef");
    }

    @org.springframework.web.bind.annotation.GetMapping("/ops/portal/lender/certificates")
    public java.util.List<Map<String, Object>> lenderCertificates() {
        return lenderDocuments.certificates(lenderScope("Certificates"));
    }

    @org.springframework.web.bind.annotation.GetMapping("/ops/portal/lender/certificates/{certificateNo}/document")
    public org.springframework.http.ResponseEntity<byte[]> lenderCertificate(@PathVariable String certificateNo) {
        return pdf("certificate-" + certificateNo + ".pdf",
                lenderDocuments.certificate(lenderScope("Certificate " + certificateNo), certificateNo));
    }

    @org.springframework.web.bind.annotation.GetMapping("/ops/portal/lender/cover-schedule")
    public org.springframework.http.ResponseEntity<byte[]> lenderCoverSchedule() {
        String lender = lenderScope("Cover schedule");
        return pdf("cover-schedule-" + lender + ".pdf", lenderDocuments.coverSchedule(lender));
    }

    private static org.springframework.http.ResponseEntity<byte[]> pdf(String name, byte[] body) {
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment().filename(name).build().toString())
                .contentType(org.springframework.http.MediaType.APPLICATION_PDF)
                .body(body);
    }

    @PostMapping("/ops/portal-requests/{ref}/process")
    public Map<String, Object> process(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return submissions.process(ref, body);
    }
}
