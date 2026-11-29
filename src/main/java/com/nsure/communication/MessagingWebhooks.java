package com.nsure.communication;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import com.nsure.servicedesk.ServiceDeskService;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The Email/WhatsApp provider's callbacks (Solution Blueprint §5 and §6):
 *
 * <ul>
 *   <li>every callback is authenticated by an HMAC-SHA256 signature of its body with this insurer's webhook secret
 *       ({@code X-Nsure-Signature: sha256=<hex>}); an unsigned or wrongly signed callback changes nothing;</li>
 *   <li><b>status</b> callbacks move a message forward to delivered, read or failed; repeats and late arrivals are
 *       harmless;</li>
 *   <li><b>inbound</b> messages are stored once per provider message id. A sender matching exactly one customer is
 *       linked to that customer's service case (the open case it names, or a new one); an unknown or ambiguous sender
 *       goes to a triage queue where a person assigns it.</li>
 * </ul>
 */
@Service
public class MessagingWebhooks {

    private final EntityManager em;
    private final CommunicationService communications;
    private final ServiceDeskService serviceDesk;
    private final PlatformSecurityContext security;
    private final ObjectMapper mapper;
    private final Outbox outbox;
    private final EvidenceChain audit;
    private final byte[] secret;
    // NS-SH09A-004 / NS-SH09B-006: inbound attachments take the upload validation and quarantine path.
    @org.springframework.beans.factory.annotation.Autowired
    private com.nsure.portfolio.DocumentQuarantine quarantine;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Value("${nsure.messaging.max-attachments:5}")
    private int maxAttachments = 5;

    public MessagingWebhooks(EntityManager em, CommunicationService communications, ServiceDeskService serviceDesk,
            PlatformSecurityContext security, ObjectMapper mapper, Outbox outbox, EvidenceChain audit,
            @Value("${nsure.messaging.webhook-secret:}") String secret,
            org.springframework.core.env.Environment environment) {
        this.outbox = outbox;
        this.audit = audit;
        this.em = em;
        this.communications = communications;
        this.serviceDesk = serviceDesk;
        this.security = security;
        this.mapper = mapper;
        // NS-SH11-001/004: the published local secret is never shared with a real installation. It is used only in a
        // dev or demo profile when none is configured; anywhere else, without a configured secret every callback is
        // refused.
        String chosen = secret == null || secret.isBlank()
                ? environment.acceptsProfiles(org.springframework.core.env.Profiles.of("(dev | demo) & !prod"))
                        ? LOCAL_SECRET : null
                : secret.trim();
        this.secret = chosen == null ? null : chosen.getBytes(StandardCharsets.UTF_8);
    }

    /** The published secret for local and demo installations only. */
    static final String LOCAL_SECRET = "local-messaging-webhook-secret";

    /** {providerMessageId, status: DELIVERED | READ | FAILED, detail}. */
    @Transactional
    public CommunicationViews.CallbackResult status(String raw, String signature) {
        JsonNode body = verified(raw, signature);
        String id = required(body, "providerMessageId");
        String status = communications.providerStatus(id, required(body, "status"), text(body, "detail"), raw);
        return new CommunicationViews.CallbackResult(status == null ? "IGNORED" : status, null);
    }

    /**
     * {providerMessageId, channel: EMAIL | WHATSAPP, from, text, receivedAt (optional ISO time), attachments (optional):
     * [{fileName, contentType, contentBase64}]}. Each attachment is validated like any upload and held in quarantine
     * (or refused, with the reason recorded); none is ever served or counted as evidence until a person releases it.
     */
    @Transactional
    public CommunicationViews.CallbackResult inbound(String raw, String signature) {
        JsonNode body = verified(raw, signature);
        String id = required(body, "providerMessageId");
        InboundCorrespondence earlier = em.createQuery(
                        "select i from InboundCorrespondence i where i.providerMessageId = :id", InboundCorrespondence.class)
                .setParameter("id", id).getResultStream().findFirst().orElse(null);
        if (earlier != null) {
            return new CommunicationViews.CallbackResult(earlier.getStatus(), earlier.getCaseRef());
        }
        String channel = required(body, "channel").toUpperCase(Locale.ROOT);
        if (!CommunicationService.EMAIL.equals(channel) && !CommunicationService.WHATSAPP.equals(channel)) {
            throw new IllegalArgumentException("channel must be EMAIL or WHATSAPP.");
        }
        LocalDateTime received = LocalDateTime.now();
        if (body.hasNonNull("receivedAt")) {
            try {
                received = LocalDateTime.parse(body.get("receivedAt").asText());
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("receivedAt must be an ISO date-time.");
            }
        }
        InboundCorrespondence message = new InboundCorrespondence(id, channel, required(body, "from"),
                required(body, "text"), received);
        List<CustomerAccount> matches = communications.customersWithContact(channel, message.getSender());
        if (matches.size() == 1) {
            CustomerAccount customer = matches.get(0);
            String caseRef = serviceDesk.linkCorrespondence(customer.getRef(), channel, message.getBody(), "system");
            message.matched(customer.getRef(), caseRef, "system");
        } else {
            message.triage(matches.isEmpty() ? "No customer has this " + label(channel) + " on file."
                    : matches.size() + " customers share this " + label(channel) + "; a person must choose.");
        }
        em.persist(message);
        em.flush();
        int[] held = attachments(message, body.path("attachments"));
        // SH09B: references only, never the sender or the text (NS-API-003).
        java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("inboundId", message.getId());
        data.put("channel", channel);
        data.put("status", message.getStatus());
        data.put("customerRef", message.getCustomerRef());
        data.put("caseRef", message.getCaseRef());
        data.put("attachmentsHeld", held[0]);
        data.put("attachmentsRefused", held[1]);
        outbox.publish(Events.INBOUND_MESSAGE_RECEIVED, "IN-" + message.getId(), data, "provider");
        return new CommunicationViews.CallbackResult(message.getStatus(), message.getCaseRef());
    }

    // ── staff triage ─────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<CommunicationViews.InboundView> list(String status) {
        security.authenticatedUser().validateHasPermissionTo("READ_COMMUNICATION");
        String filter = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        jakarta.persistence.TypedQuery<InboundCorrespondence> query = em.createQuery("select i from InboundCorrespondence i"
                + (filter == null ? "" : " where i.status = :s") + " order by i.receivedAt desc, i.id desc",
                InboundCorrespondence.class);
        if (filter != null) {
            query.setParameter("s", filter);
        }
        return query.setMaxResults(200).getResultStream().map(CommunicationViews.InboundView::of).toList();
    }

    /** How a person may verify who sent an unverified reply before linking it (AT-SH09B-03). */
    static final List<String> VERIFICATION_METHODS = List.of("Called back on the registered number",
            "Replied to the registered email address and got a confirmation", "Security questions answered",
            "Identity document checked in person");

    /**
     * Completes the verification task (AT-SH09B-03): {customerRef, method, note}. The person records how they verified
     * that the customer sent the message; only then is it linked to that customer's case. Written to the evidence chain.
     */
    @Transactional
    public CommunicationViews.InboundView assign(Long id, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_COMMUNICATION");
        InboundCorrespondence message = triageTask(id);
        String customerRef = required(body, "customerRef").toUpperCase(Locale.ROOT);
        String method = text(body, "method");
        if (method == null || !VERIFICATION_METHODS.contains(method)) {
            throw new IllegalArgumentException("Record how you verified the sender: " + String.join("; ",
                    VERIFICATION_METHODS) + ".");
        }
        String note = text(body, "note");
        if (note != null && note.length() > 500) {
            throw new IllegalArgumentException("Keep the note to 500 characters.");
        }
        String caseRef = serviceDesk.linkCorrespondence(customerRef, message.getChannel(), message.getBody(),
                user.getUsername());
        message.verified(customerRef, caseRef, method, note, user.getUsername());
        Long caseId = jdbc.queryForObject("select id from svc_case where record_ref = ?", Long.class, caseRef);
        quarantine.moveInboundToCase(message.getId(), caseId, caseRef);
        audit.record(user.getUsername(), "Inbound sender verified", "Customer", customerRef,
                "Inbound " + message.getId() + " by " + message.getChannel() + ": " + method
                        + (note == null ? "" : " · " + note));
        return CommunicationViews.InboundView.of(message);
    }

    /** {release?}: takes the verification task, or gives it back. */
    @Transactional
    public CommunicationViews.InboundView own(Long id, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_COMMUNICATION");
        InboundCorrespondence message = triageTask(id);
        boolean release = body != null && body.path("release").asBoolean(false);
        if (!release && message.getTaskOwner() != null && !message.getTaskOwner().equalsIgnoreCase(user.getUsername())) {
            throw new ConflictException("This verification task is already being worked by " + message.getTaskOwner()
                    + ".");
        }
        message.own(release ? null : user.getUsername());
        return CommunicationViews.InboundView.of(message);
    }

    private InboundCorrespondence triageTask(Long id) {
        InboundCorrespondence message = em.find(InboundCorrespondence.class, id);
        if (message == null) {
            throw new NotFoundException("Inbound message " + id + " not found");
        }
        if (!InboundCorrespondence.TRIAGE.equals(message.getStatus())) {
            throw new ConflictException("This message is already linked to " + message.getCaseRef() + ".");
        }
        return message;
    }

    /**
     * Validates and quarantines each attachment: [held, refused]. A linked message's files wait as evidence on its
     * case; an unverified sender's wait on the message itself until the sender is verified.
     */
    private int[] attachments(InboundCorrespondence message, JsonNode list) {
        int[] counts = new int[2];
        if (list == null || !list.isArray()) {
            return counts;
        }
        Long caseId = message.getCaseRef() == null ? null
                : jdbc.queryForObject("select id from svc_case where record_ref = ?", Long.class, message.getCaseRef());
        String customerName = message.getCustomerRef() == null ? "" : jdbc.queryForList("select name from ins_customer"
                + " where record_ref = ?", String.class, message.getCustomerRef()).stream().findFirst().orElse("");
        int n = 0;
        for (JsonNode a : list) {
            n++;
            String name = a.path("fileName").asText("attachment").trim();
            name = name.length() > 255 ? name.substring(name.length() - 255) : name;
            String declared = a.path("contentType").asText("");
            byte[] bytes = new byte[0];
            String refused = null;
            Long uploadId = null;
            if (n > maxAttachments) {
                refused = "More than " + maxAttachments + " attachments on one message";
            } else {
                try {
                    String encoded = a.path("contentBase64").asText("");
                    // Base64 is 4/3 of the bytes: refuse an oversized file before decoding it.
                    if (encoded.length() > (com.nsure.portfolio.DocumentIntake.MAX_BYTES / 3 + 1) * 4 + 4) {
                        throw new IllegalArgumentException("Files can be at most 10 MB.");
                    }
                    bytes = java.util.Base64.getMimeDecoder().decode(encoded);
                    com.nsure.portfolio.DocumentIntake.Upload upload = com.nsure.portfolio.DocumentIntake.read(bytes, name);
                    boolean linked = caseId != null;
                    uploadId = quarantine.receiveEvidence(linked ? com.nsure.portfolio.DocumentQuarantine.SERVICE_CASE
                                    : com.nsure.portfolio.DocumentQuarantine.INBOUND, linked ? caseId : message.getId(),
                            linked ? message.getCaseRef() : "IN-" + message.getId(), customerName, upload,
                            "Inbound " + label(message.getChannel()).replace(" address", "").replace(" number", "")
                                    + " attachment", "inbound:" + message.getChannel().toLowerCase(Locale.ROOT),
                            "INBOUND_" + message.getChannel()).getId();
                } catch (IllegalArgumentException invalid) {
                    refused = invalid.getMessage();
                }
            }
            jdbc.update("insert into com_inbound_attachment (inbound_id, file_name, declared_type, size_bytes, outcome,"
                    + " upload_id, reason, received_at) values (?, ?, ?, ?, ?, ?, ?, ?)", message.getId(),
                    name.isEmpty() ? "attachment" : name, declared.length() > 100 ? declared.substring(0, 100) : declared,
                    bytes.length, refused == null ? "QUARANTINED" : "REFUSED", uploadId,
                    refused == null ? null : refused.length() > 300 ? refused.substring(0, 300) : refused,
                    LocalDateTime.now());
            counts[refused == null ? 0 : 1]++;
        }
        return counts;
    }

    /** An inbound message's attachments with their outcome and, while held, the quarantine state. */
    @Transactional(readOnly = true)
    public List<java.util.Map<String, Object>> attachmentsOf(Long id) {
        security.authenticatedUser().validateHasPermissionTo("READ_COMMUNICATION");
        if (em.find(InboundCorrespondence.class, id) == null) {
            throw new NotFoundException("Inbound message " + id + " not found");
        }
        return jdbc.queryForList("select a.id, a.file_name, a.declared_type, a.size_bytes, a.outcome, a.upload_id,"
                + " a.reason, a.received_at, q.status as quarantine_status, q.owner_kind, q.owner_ref from"
                + " com_inbound_attachment a left join doc_quarantine q on q.id = a.upload_id where a.inbound_id = ?"
                + " order by a.id", id).stream().map(r -> {
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    r.forEach((k, v) -> {
                        String[] parts = k.toLowerCase(Locale.ROOT).split("_");
                        StringBuilder key = new StringBuilder(parts[0]);
                        for (int i = 1; i < parts.length; i++) {
                            key.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
                        }
                        m.put(key.toString(), v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v);
                    });
                    return m;
                }).toList();
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private JsonNode verified(String raw, String signature) {
        if (secret == null) {
            throw new NoAuthorizationException("Messaging callbacks are not configured on this installation"
                    + " (nsure.messaging.webhook-secret).");
        }
        String expected = "sha256=" + hmac(raw == null ? "" : raw);
        if (signature == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                signature.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            throw new NoAuthorizationException("The callback signature is missing or does not match.");
        }
        try {
            return mapper.readTree(raw);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("The callback body is not valid JSON.");
        }
    }

    /** The signature a provider computes: hex HMAC-SHA256 of the raw body with the shared secret. */
    String hmac(String raw) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String label(String channel) {
        return CommunicationService.EMAIL.equals(channel) ? "email address" : "WhatsApp number";
    }

    private static String required(JsonNode body, String field) {
        String value = text(body, field);
        if (value == null) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " is required.");
        }
        return value;
    }

    private static String text(JsonNode body, String field) {
        return body == null || !body.hasNonNull(field) || body.get(field).asText().isBlank() ? null
                : body.get(field).asText().trim();
    }
}
