package com.nsure.security.command;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.domain.CommandSource;
import com.nsure.audit.repository.CommandSourceRepository;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.domain.Permission;
import com.nsure.security.domain.Role;
import com.nsure.security.repository.AppUserRepository;
import com.nsure.security.repository.PermissionRepository;
import com.nsure.security.repository.RoleRepository;
import com.nsure.security.service.PlatformSecurityContext;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-UX-004: what a maker-checker change in the generic approval inbox would do, before the checker decides. For a
 * user, role or permission change it lists each field's value now and as proposed, and the effect: the permission
 * codes a login gains or loses, the users a role change reaches and what they gain or lose, desk access, and whether
 * a password changes (never the password). Read-only: nothing is applied here.
 */
@Service
public class ApprovalImpact {

    private final CommandSourceRepository commands;
    private final AppUserRepository users;
    private final RoleRepository roles;
    private final PermissionRepository permissions;
    private final PlatformSecurityContext security;
    private final ObjectMapper mapper;

    public ApprovalImpact(CommandSourceRepository commands, AppUserRepository users, RoleRepository roles,
            PermissionRepository permissions, PlatformSecurityContext security, ObjectMapper mapper) {
        this.commands = commands;
        this.users = users;
        this.roles = roles;
        this.permissions = permissions;
        this.security = security;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> impact(Long id) {
        AppUser caller = security.authenticatedUser();
        caller.validateHasReadPermission("AUDIT");
        CommandSource command = commands.findById(id).orElseThrow(() -> new NotFoundException("Audit not found"));
        JsonNode body = read(command.getCommandAsJson());
        String action = command.getActionName();
        String entity = command.getEntityName();
        List<Map<String, Object>> changes = new ArrayList<>();
        List<String> effects = new ArrayList<>();
        String subject;
        switch (entity) {
            case "USER" -> subject = user(action, command.getResourceId(), body, changes, effects);
            case "ROLE" -> subject = role(action, command.getResourceId(), body, changes, effects);
            case "PERMISSION" -> subject = permission(command.getResourceId(), body, changes, effects);
            default -> {
                subject = entity + (command.getResourceId() == null ? "" : " #" + command.getResourceId());
                body.fields().forEachRemaining(e -> change(changes, e.getKey(), null, text(e.getValue())));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("commandId", command.getId());
        out.put("action", action);
        out.put("entity", entity);
        out.put("subject", subject);
        out.put("status", command.getStatus());
        out.put("changes", changes);
        out.put("effects", effects.isEmpty() ? List.of("No change to what anyone may do.") : effects);
        return out;
    }

    // ── users ─────────────────────────────────────────────────────────────────────────────────────

    private String user(String action, Long id, JsonNode body, List<Map<String, Object>> changes, List<String> effects) {
        AppUser current = id == null ? null : users.findById(id).orElse(null);
        Set<Role> before = current == null || "CREATE".equals(action) ? Set.of() : current.getRoles();
        Set<Role> after;
        if ("DELETE".equals(action)) {
            after = Set.of();
        } else if (body.has("roleIds") && body.get("roleIds").isArray()) {
            List<Long> ids = new ArrayList<>();
            body.get("roleIds").forEach(r -> ids.add(r.asLong()));
            after = new java.util.HashSet<>(roles.findAllById(ids));
        } else {
            after = before;
        }
        String username = body.hasNonNull("username") ? body.get("username").asText()
                : current == null ? "(new user)" : current.getUsername();
        if (!"DELETE".equals(action)) {
            if (current == null || !Objects.equals(current.getUsername(), username)) {
                change(changes, "Username", current == null ? null : current.getUsername(), username);
            }
            if (body.has("enabled")) {
                Boolean was = current == null || "CREATE".equals(action) ? null : current.isEnabled();
                boolean will = body.get("enabled").asBoolean();
                if (!Objects.equals(was, will)) {
                    change(changes, "Enabled", was == null ? null : String.valueOf(was), String.valueOf(will));
                }
                if (Boolean.TRUE.equals(was) && !will) {
                    effects.add(username + " can no longer sign in.");
                }
            }
        } else {
            change(changes, "User", username, null);
            effects.add(username + " is removed and can no longer sign in.");
        }
        String rolesBefore = names(before);
        String rolesAfter = names(after);
        if (!rolesBefore.equals(rolesAfter)) {
            change(changes, "Roles", rolesBefore.isEmpty() ? null : rolesBefore, rolesAfter.isEmpty() ? null : rolesAfter);
        }
        if (body.hasNonNull("passwordHash") || body.hasNonNull("password")) {
            change(changes, "Password", "(current)", "(new password, not shown)");
            effects.add("The password changes and every open session of " + username + " ends.");
        }
        permissionEffect(username, codes(before), codes(after), effects);
        boolean deskBefore = before.stream().anyMatch(r -> !r.isDisabled() && r.isDeskAccess());
        boolean deskAfter = after.stream().anyMatch(r -> !r.isDisabled() && r.isDeskAccess());
        if (deskBefore != deskAfter) {
            effects.add(username + (deskAfter ? " gains" : " loses") + " access to the staff workspace.");
        }
        return "User " + username;
    }

    // ── roles ─────────────────────────────────────────────────────────────────────────────────────

    private String role(String action, Long id, JsonNode body, List<Map<String, Object>> changes, List<String> effects) {
        Role role = id == null ? null : roles.findById(id).orElse(null);
        String name = body.hasNonNull("name") ? body.get("name").asText() : role == null ? "(new role)" : role.getName();
        List<AppUser> holders = role == null ? List.of() : users.findAll().stream()
                .filter(u -> u.getRoles() != null && u.getRoles().stream().anyMatch(r -> r.getId().equals(role.getId())))
                .toList();
        String reach = holders.isEmpty() ? "no user" : holders.size() + " user(s): " + holders.stream()
                .map(AppUser::getUsername).sorted().limit(10).collect(Collectors.joining(", "))
                + (holders.size() > 10 ? ", …" : "");
        Set<String> current = role == null ? Set.of() : codes(Set.of(role));
        switch (action) {
            case "PERMISSIONS" -> {
                Set<String> next = new TreeSet<>(role == null ? Set.of() : role.getPermissions().stream()
                        .map(Permission::getCode).collect(Collectors.toSet()));
                JsonNode map = body.path("permissions");
                for (Iterator<Map.Entry<String, JsonNode>> it = map.fields(); it.hasNext();) {
                    Map.Entry<String, JsonNode> e = it.next();
                    if (e.getValue().asBoolean()) {
                        next.add(e.getKey());
                    } else {
                        next.remove(e.getKey());
                    }
                }
                Set<String> before = new TreeSet<>(role == null ? Set.of() : role.getPermissions().stream()
                        .map(Permission::getCode).collect(Collectors.toSet()));
                Set<String> granted = new TreeSet<>(next);
                granted.removeAll(before);
                Set<String> removed = new TreeSet<>(before);
                removed.removeAll(next);
                change(changes, "Permissions", String.join(", ", before), String.join(", ", next));
                if (!granted.isEmpty()) {
                    effects.add("Grants " + String.join(", ", granted) + " to " + reach + ".");
                }
                if (!removed.isEmpty()) {
                    effects.add("Removes " + String.join(", ", removed) + " from " + reach
                            + " (unless another of their roles grants it).");
                }
            }
            case "DELETE" -> {
                change(changes, "Role", name, null);
                effects.add("Role " + name + " is deleted; " + reach + " lose what it granted"
                        + (current.isEmpty() ? "." : ": " + String.join(", ", current) + "."));
            }
            default -> {
                compare(changes, "Name", role == null ? null : role.getName(), body, "name");
                compare(changes, "Description", role == null ? null : role.getDescription(), body, "description");
                Boolean disabledBefore = role == null ? null : role.isDisabled();
                Boolean deskBefore = role == null ? null : role.isDeskAccess();
                compare(changes, "Disabled", disabledBefore == null ? null : String.valueOf(disabledBefore), body,
                        "disabled");
                compare(changes, "Desk access", deskBefore == null ? null : String.valueOf(deskBefore), body,
                        "deskAccess");
                if (body.has("disabled") && body.get("disabled").asBoolean() && !Boolean.TRUE.equals(disabledBefore)) {
                    effects.add("Disabling " + name + " withdraws what it grants from " + reach
                            + (current.isEmpty() ? "." : ": " + String.join(", ", current) + "."));
                }
                if (body.has("disabled") && !body.get("disabled").asBoolean() && Boolean.TRUE.equals(disabledBefore)) {
                    effects.add("Enabling " + name + " gives " + reach + " what it grants"
                            + (current.isEmpty() ? "." : ": " + String.join(", ", current) + "."));
                }
                if (body.has("deskAccess") && !Objects.equals(body.get("deskAccess").asBoolean(), deskBefore)) {
                    effects.add(reach.substring(0, 1).toUpperCase() + reach.substring(1)
                            + (body.get("deskAccess").asBoolean() ? " gain" : " lose") + " the staff workspace through "
                            + name + ".");
                }
                if ("CREATE".equals(action)) {
                    effects.add("A new role " + name + " with no users yet.");
                }
            }
        }
        return "Role " + name;
    }

    private String permission(Long id, JsonNode body, List<Map<String, Object>> changes, List<String> effects) {
        Permission p = id == null ? null : permissions.findById(id).orElse(null);
        compare(changes, "Group", p == null ? null : p.getGrouping(), body, "grouping");
        compare(changes, "Function", p == null ? null : p.getFunctionName(), body, "functionName");
        compare(changes, "Maker-checker", p == null ? null : String.valueOf(p.isCanMakerChecker()), body,
                "canMakerChecker");
        if (body.has("canMakerChecker") && p != null && body.get("canMakerChecker").asBoolean() != p.isCanMakerChecker()) {
            effects.add(body.get("canMakerChecker").asBoolean() ? "Changes made with " + p.getCode()
                    + " will wait for a second person." : "Changes made with " + p.getCode()
                    + " will apply without a second person.");
        }
        return "Permission " + (p == null ? "#" + id : p.getCode());
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private static void permissionEffect(String who, Set<String> before, Set<String> after, List<String> effects) {
        Set<String> gained = new TreeSet<>(after);
        gained.removeAll(before);
        Set<String> lost = new TreeSet<>(before);
        lost.removeAll(after);
        if (!gained.isEmpty()) {
            effects.add(who + " gains " + String.join(", ", gained) + ".");
        }
        if (!lost.isEmpty()) {
            effects.add(who + " loses " + String.join(", ", lost) + ".");
        }
    }

    /** The codes enabled roles grant. */
    private static Set<String> codes(Set<Role> held) {
        return held.stream().filter(r -> !r.isDisabled()).flatMap(r -> r.getPermissions().stream())
                .map(Permission::getCode).collect(Collectors.toCollection(TreeSet::new));
    }

    private static String names(Set<Role> held) {
        return held.stream().map(Role::getName).sorted().collect(Collectors.joining(", "));
    }

    private static void compare(List<Map<String, Object>> changes, String label, String before, JsonNode body,
            String field) {
        if (body.has(field)) {
            String after = text(body.get(field));
            if (!Objects.equals(before, after)) {
                change(changes, label, before, after);
            }
        }
    }

    private static void change(List<Map<String, Object>> changes, String field, String before, String after) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", field);
        c.put("before", before);
        c.put("after", after);
        changes.add(c);
    }

    private static String text(JsonNode v) {
        if (v == null || v.isNull()) {
            return null;
        }
        if (v.isArray()) {
            List<String> parts = new ArrayList<>();
            v.forEach(x -> parts.add(x.asText()));
            return String.join(", ", parts);
        }
        return v.isValueNode() ? v.asText() : v.toString();
    }

    private JsonNode read(String json) {
        try {
            return json == null || json.isBlank() ? mapper.createObjectNode() : mapper.readTree(json);
        } catch (JsonProcessingException e) {
            return mapper.createObjectNode();
        }
    }
}
