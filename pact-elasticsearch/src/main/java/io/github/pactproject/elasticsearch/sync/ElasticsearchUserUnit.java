package io.github.pactproject.elasticsearch.sync;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.exception.ValidationException;
import io.github.pactproject.elasticsearch.ElasticsearchConfig;
import io.github.pactproject.elasticsearch.api.ElasticsearchClient;
import io.github.pactproject.elasticsearch.api.ElasticsearchClientException;
import io.github.pactproject.elasticsearch.api.ElasticsearchPrivileges;
import io.github.pactproject.elasticsearch.compile.ElasticsearchRoleCompiler;
import io.github.pactproject.elasticsearch.model.ElasticsearchRole;
import io.github.pactproject.spi.*;

import java.util.*;

import static io.github.pactproject.elasticsearch.sync.ElasticsearchDocuments.*;

/** A native username and its privately owned generated role form one recovery boundary. */
public final class ElasticsearchUserUnit implements Unit<ElasticsearchUserUnit.Binding> {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ElasticsearchUserUnit.class);

    public record Credential(String source, String version) {
        public Credential {
            if (source.isBlank() || version.isBlank()) throw new IllegalArgumentException("Invalid password reference");
        }
    }

    public record Binding(String endpoint, String principal, Credential credential) {
        public Binding {
            if (endpoint.isBlank() || principal.isBlank()) throw new IllegalArgumentException("Invalid Elasticsearch binding");
        }
    }

    private record Input(String user, String generated, ElasticsearchRole role, Identity identity) {
        boolean active() { return role != null || identity != null; }
        Set<String> assignments() { return role == null ? Set.of() : role.assignedRoles(); }
        String source() { return identity == null ? null : identity.passwordSource(); }
        Credential credential() {
            return source() == null || identity.passwordVersion() == null ? null
                    : new Credential(source(), identity.passwordVersion());
        }
    }

    private record Diff(JsonNode user, JsonNode definition, Set<String> wanted, boolean create,
                        boolean putRole, boolean assign, boolean deleteRole, boolean rotate) {
        boolean empty() { return !create && !putRole && !assign && !deleteRole && !rotate; }
    }

    private final String backend;
    private final ElasticsearchConfig config;
    private final ElasticsearchClient client;
    private final Input input;
    private final Catalog catalog;

    /** Two privilege catalog reads shared by all users in this pass. */
    public static final class Catalog {
        private ElasticsearchPrivileges checked;
        private ElasticsearchPrivileges current;

        private ElasticsearchPrivileges privileges(ElasticsearchClient client, boolean applying) throws ElasticsearchClientException {
            if (applying) {
                if (current == null) current = client.getPrivileges();
                return current;
            }
            if (checked == null) checked = client.getPrivileges();
            return checked;
        }
    }

    public ElasticsearchUserUnit(String backend, ElasticsearchConfig config, ElasticsearchClient client,
                                 Catalog catalog, String user, ElasticsearchRole role, Identity identity) {
        this.backend = backend;
        this.config = config;
        this.client = client;
        this.catalog = catalog;
        input = new Input(user, ElasticsearchRoleCompiler.roleName(backend, user), role, identity);
    }

    @Override public StateType<Binding> stateType() { return new StateType<>(2, Binding.class); }

    private Binding recovery(Optional<Binding> state) throws BackendException {
        var endpoint = config.endpoint().toString();
        var previous = state.orElse(null);
        if (previous != null && (!endpoint.equals(previous.endpoint()) || !input.user().equals(previous.principal()))) {
            throw new BackendException("Incompatible Elasticsearch binding for " + input.user());
        }
        if (!input.active() && previous == null) throw new BackendException("Missing Elasticsearch cleanup binding");
        // Clear confirmation before rotation. A lost response must retry even if the Secret reverts.
        if (previous != null && Objects.equals(previous.credential(), input.credential())) return previous;
        return new Binding(endpoint, input.user(), null);
    }

    @Override public String preview(Optional<Binding> state) throws BackendException {
        var user = input.user();
        var generated = input.generated();
        var diff = inspect(recovery(state), false);
        var changes = new ArrayList<String>();
        if (diff.create()) changes.add("Create native user " + user);
        if (diff.putRole()) changes.add("Write generated role " + generated);
        if (diff.assign()) changes.add("Set roles of " + user + " to " + diff.wanted());
        if (diff.deleteRole()) changes.add("Delete generated role " + generated);
        if (diff.rotate()) changes.add("Update password of " + user);
        if (input.source() != null && input.identity().password() == null) {
            changes.add("Password Secret must be resolved before execution");
        }
        return String.join("\n", changes);
    }

    private Diff validate(Binding binding) throws BackendException {
        var user = input.user();
        if (input.source() != null && (input.source().isBlank() || input.identity().password() == null)) {
            throw new BackendException("Missing resolved password Secret for " + user);
        }
        return inspect(binding, false);
    }

    private Diff inspect(Binding recovery, boolean applying) throws BackendException {
        var user = input.user();
        var generated = input.generated();
        var role = input.role();
        try {
            if (role != null && role.hasPrivileges()) {
                ElasticsearchSync.validatePrivileges(role, catalog.privileges(client, applying));
            }
            ElasticsearchSync.validateAssignments(client, input.assignments());
            var actual = readOwnedRole(user, generated);
            var account = readUser(user);
            ElasticsearchSync.validateUser(user, account, config, input.active(), input.identity());
            var current = roles(account);
            var wanted = new TreeSet<>(input.assignments());
            var definition = role != null && role.hasPrivileges() ? ElasticsearchDocuments.role(backend, role) : null;
            if (definition != null) wanted.add(generated);
            log.debug("backend={} phase=plan principal={} role={} actual_assignments={} desired_assignments={}",
                    backend, user, generated, current.size(), wanted.size());
            return new Diff(account, definition, wanted, account == null && input.active(),
                    definition != null && !sameRole(actual, definition), !current.equals(wanted),
                    definition == null && actual != null, account != null && input.source() != null && recovery.credential() == null);
        } catch (ValidationException | ElasticsearchClientException e) {
            throw new BackendException("Cannot validate Elasticsearch user " + user, e);
        }
    }

    private JsonNode readOwnedRole(String user, String generated) throws ElasticsearchClientException, BackendException {
        var actual = client.getRole(generated);
        if (actual != null && !owned(actual, backend, user)) {
            throw new BackendException("Elasticsearch generated role collision for " + user);
        }
        return actual;
    }

    private JsonNode readUser(String user) throws ElasticsearchClientException, BackendException {
        var account = client.getUser(user);
        if (account == null) return null;
        if (!account.path("roles").isArray() || !user.equals(account.path("username").asText())
                || !account.path("enabled").isBoolean() || !account.path("metadata").isObject()) {
            throw new BackendException("Incomplete native account response for " + user);
        }
        for (var name : account.path("roles")) {
            if (!name.isTextual() || name.asText().isBlank()) throw new BackendException("Invalid role of " + user);
        }
        return account;
    }

    @FunctionalInterface
    private interface Write {
        void run() throws ElasticsearchClientException;
    }

    private void write(String user, String action, Write operation) throws ElasticsearchClientException {
        log.debug("backend={} action={} principal={} result=started", backend, action, user);
        try {
            operation.run();
            log.debug("backend={} action={} principal={} result=completed", backend, action, user);
        } catch (ElasticsearchClientException e) {
            log.warn("backend={} action={} principal={} result=failed", backend, action, user);
            throw e;
        }
    }

    @Override public Optional<Binding> apply(UnitContext<Binding> context) throws BackendException {
        var recovery = recovery(context.previous());
        var initial = validate(recovery);
        context.begin(recovery);
        var confirmed = new Binding(recovery.endpoint(), input.user(), input.credential());
        if (initial.empty() && input.active() && confirmed.equals(context.previous().orElse(null))) {
            return Optional.of(confirmed);
        }
        var user = input.user();
        var generated = input.generated();
        var identity = input.identity();
        var diff = inspect(recovery, true);
        try {
            var account = diff.user();
            if (diff.create()) {
                if (readUser(user) != null) throw new BackendException("Native user appeared during creation");
                var body = JSON.createObjectNode();
                body.putArray("roles");
                body.put("enabled", true);
                body.put("password", identity.password() == null ? ElasticsearchSync.generatedPassword() : identity.password().reveal());
                write(user, "ensure_user", () -> client.putUser(user, body));
                account = readUser(user);
                if (account == null || !roles(account).isEmpty()) throw new BackendException("Unexpected account after creation");
                ElasticsearchSync.validateUser(user, account, config, true, identity);
            }
            if (diff.putRole()) {
                readOwnedRole(user, generated);
                write(user, "put_role", () -> client.putRole(generated, diff.definition()));
            }
            if (diff.assign()) {
                // A role can disappear or be replaced after inspect(), including after our own PUT.
                ElasticsearchSync.validateAssignments(client, input.assignments());
                if (diff.definition() != null && !sameRole(readOwnedRole(user, generated), diff.definition())) {
                    throw new BackendException("Generated role changed before assignment for " + user);
                }
                if (!account.equals(readUser(user))) throw new BackendException("Native user changed during reconciliation");
                var update = userUpdate(account, diff.wanted());
                write(user, "assign_roles", () -> client.putUser(user, update));
            }
            if (diff.deleteRole()) {
                if (roles(readUser(user)).contains(generated)) throw new BackendException("Generated role still assigned");
                if (readOwnedRole(user, generated) != null) write(user, "delete_role", () -> client.deleteRole(generated));
            }
            if (diff.rotate()) {
                var current = readUser(user);
                if (current == null || !userUpdate(account, diff.wanted()).equals(userUpdate(current, roles(current)))) {
                    throw new BackendException("Native user changed before password rotation for " + user);
                }
                write(user, "update_password", () -> client.updatePassword(user, identity.password().reveal()));
            }
            var actual = readUser(user);
            ElasticsearchSync.validateAssignments(client, input.assignments());
            if ((input.active() && actual == null) || (actual != null && !roles(actual).equals(diff.wanted()))
                    || !sameRole(readOwnedRole(user, generated), diff.definition())) {
                throw new BackendException("Elasticsearch verification failed for " + user);
            }
            if (!input.active()) return Optional.empty();
            return Optional.of(confirmed);
        } catch (ElasticsearchClientException | ValidationException e) {
            throw new BackendException("Failed to reconcile Elasticsearch user " + user, e);
        }
    }
}
