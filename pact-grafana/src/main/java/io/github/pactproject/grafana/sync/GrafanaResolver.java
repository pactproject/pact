package io.github.pactproject.grafana.sync;

import io.github.pactproject.api.exception.ValidationException;
import io.github.pactproject.grafana.api.*;
import io.github.pactproject.grafana.model.*;
import java.util.*;
import java.util.function.BiPredicate;

/** One fresh, complete, read-only catalog per preparation/application. */
public final class GrafanaResolver {
    private final Map<GrafanaResource, GrafanaObject> objects = new TreeMap<>();
    private final Map<String, List<GrafanaUser>> users = new TreeMap<>();
    private final Map<String, List<GrafanaResource>> folderPaths = new TreeMap<>();

    public GrafanaResolver(GrafanaClient client) throws GrafanaClientException, ValidationException {
        this(client, (resource, title) -> true);
    }

    public GrafanaResolver(GrafanaClient client, BiPredicate<GrafanaResource, String> candidate)
            throws GrafanaClientException, ValidationException {
        client.verifyOrganization();
        var userIds = new HashSet<Long>();
        for (var user : client.users()) {
            if (!userIds.add(user.id())) throw invalid("duplicate user ID: " + user.id());
            users.computeIfAbsent(user.login(), ignored -> new ArrayList<>()).add(user);
        }
        for (var object : client.objects(candidate)) {
            if (objects.putIfAbsent(object.resource(), object) != null) throw invalid("duplicate resource: " + object.resource());
        }
        for (var object : objects.values()) {
            if (!object.parentUid().isEmpty() && !objects.containsKey(folder(object.parentUid()))) {
                throw invalid("missing catalog parent '" + object.parentUid() + "' for " + object.resource());
            }
        }
        for (var object : objects.values()) {
            if (object.resource().kind() == GrafanaResource.Kind.FOLDER) {
                String path = path(object, new HashSet<>());
                folderPaths.computeIfAbsent(path, ignored -> new ArrayList<>()).add(object.resource());
            }
        }
    }

    /** Include every possible match, even a folder whose title itself contains slashes. */
    public static BiPredicate<GrafanaResource, String> candidates(Collection<GrafanaDeclaration.Target> targets) {
        var resources = new HashSet<GrafanaResource>();
        var folders = new HashSet<String>();
        var dashboards = new HashSet<String>();
        for (var target : targets) {
            if (target.folderUid() != null) resources.add(folder(target.folderUid()));
            if (target.dashboardUid() != null) resources.add(dashboard(target.dashboardUid()));
            if (target.dashboard() != null) dashboards.add(target.dashboard());
            var path = target.folder();
            if (path != null && !path.equals("/")) {
                folders.add(path);
                for (int i = path.indexOf('/'); i >= 0; i = path.indexOf('/', i + 1)) {
                    folders.add(path.substring(i + 1));
                }
            }
        }
        return (resource, title) -> resources.contains(resource)
                || (resource.kind() == GrafanaResource.Kind.FOLDER ? folders : dashboards).contains(title);
    }

    public record Resolved(List<GrafanaPermission> permissions, Set<GrafanaDeclaration.Target> targets) {}

    public Map<GrafanaResource, Resolved> resolve(List<GrafanaDeclaration> declarations) throws ValidationException {
        var grants = new TreeMap<GrafanaResource, Map<Long, Integer>>();
        var targets = new HashMap<GrafanaResource, Set<GrafanaDeclaration.Target>>();
        for (var declaration : declarations) {
            var resource = resource(declaration.target(), false);
            targets.computeIfAbsent(resource, ignored -> new HashSet<>()).add(declaration.target());
            var entries = grants.computeIfAbsent(resource, ignored -> new TreeMap<>());
            var matches = users.getOrDefault(declaration.principal(), List.of());
            if (matches.size() != 1) throw invalid("user '" + declaration.principal() + "' is "
                    + (matches.isEmpty() ? "missing; the user must first sign in through OIDC in this organization" : "ambiguous"));
            entries.merge(matches.getFirst().id(), declaration.permission(), Math::max);
        }
        var result = new TreeMap<GrafanaResource, Resolved>();
        grants.forEach((resource, entries) -> {
            var permissions = entries.entrySet().stream()
                    .map(entry -> GrafanaPermission.user(entry.getKey(), entry.getValue())).sorted().toList();
            result.put(resource, new Resolved(permissions, Set.copyOf(targets.get(resource))));
        });
        return Map.copyOf(result);
    }

    public boolean exists(GrafanaResource resource) { return objects.containsKey(resource); }

    /** Compare validated login bindings before aggregation can hide an exchange of numeric IDs. */
    public boolean sameUser(String login, GrafanaResolver other) {
        return Objects.equals(users.get(login), other.users.get(login));
    }

    public GrafanaResource resource(GrafanaDeclaration.Target target, boolean previous) throws ValidationException {
        if (previous && target.dashboardUid() != null && !objects.containsKey(dashboard(target.dashboardUid()))) return null;
        String parent = null;
        if (target.folderUid() != null) {
            parent = target.folderUid();
            if (!objects.containsKey(folder(parent))) {
                if (previous) return null;
                throw invalid("folder UID not found: " + parent);
            }
        } else if (target.folder() != null) {
            if (target.folder().equals("/")) parent = "";
            else {
                var matches = folderPaths.getOrDefault(target.folder(), List.of());
                if (previous && matches.isEmpty()) return null;
                if (matches.size() != 1) throw invalid("folder path '" + target.folder() + "' is "
                        + (matches.isEmpty() ? "missing" : "ambiguous"));
                parent = matches.getFirst().uid();
            }
        }
        if (!target.isDashboard()) return folder(parent);
        if (target.dashboardUid() != null) {
            var reference = dashboard(target.dashboardUid());
            var object = objects.get(reference);
            if (object == null) {
                if (previous) return null;
                throw invalid("dashboard UID not found: " + reference.uid());
            }
            if (parent != null && !object.parentUid().equals(parent)) {
                if (previous) return null;
                throw invalid("dashboard UID belongs to another folder: " + reference.uid());
            }
            return reference;
        }
        String expectedParent = parent;
        var matches = objects.values().stream().filter(object -> object.resource().kind() == GrafanaResource.Kind.DASHBOARD
                && object.title().equals(target.dashboard()) && object.parentUid().equals(expectedParent)).toList();
        if (previous && matches.isEmpty()) return null;
        if (matches.size() != 1) throw invalid("dashboard '" + target.dashboard() + "' in the selected folder is "
                + (matches.isEmpty() ? "missing" : "ambiguous"));
        return matches.getFirst().resource();
    }

    private String path(GrafanaObject object, Set<String> visiting) throws ValidationException {
        if (!visiting.add(object.resource().uid())) throw invalid("folder catalog contains a parent cycle");
        if (object.parentUid().isEmpty()) return object.title();
        return path(objects.get(folder(object.parentUid())), visiting) + "/" + object.title();
    }

    private static GrafanaResource folder(String uid) { return new GrafanaResource(GrafanaResource.Kind.FOLDER, uid); }
    private static GrafanaResource dashboard(String uid) { return new GrafanaResource(GrafanaResource.Kind.DASHBOARD, uid); }
    private static ValidationException invalid(String message) { return new ValidationException("Grafana " + message); }
}
