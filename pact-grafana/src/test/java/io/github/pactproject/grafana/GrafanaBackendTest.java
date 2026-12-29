package io.github.pactproject.grafana;

import io.github.pactproject.core.UnitSession;

import io.github.pactproject.api.*;
import io.github.pactproject.api.exception.*;
import io.github.pactproject.grafana.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.pactproject.grafana.GrafanaCompilerTest.*;
import static io.github.pactproject.grafana.model.GrafanaResource.Kind.*;

class GrafanaBackendTest {
    @Test void nativeDiagnosticsDistinguishLostResponsesFromConfirmedWrites() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(io.github.pactproject.grafana.sync.GrafanaSynchronizer.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        var oldLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        try {
            var client = new FakeGrafanaClient();
            client.add(FOLDER, "f", "F", "");
            client.lostResponses.add(1);
            var backend = new UnitSession(new GrafanaUnits("monitoring", GrafanaConfig.from(java.util.Map.of("endpoint", "https://grafana.test", "org-id", "1", "token", "test")), client));
            assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folderUid", "f"), "View"))));
            String logs = appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).collect(java.util.stream.Collectors.joining("\n"));
            assertTrue(logs.contains("backend=monitoring action=replace_acl result=started"));
            assertTrue(logs.contains("action=replace_acl result=failed"));
            assertFalse(logs.contains("action=replace_acl result=completed"));
            assertTrue(logs.contains("uid=f"));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(oldLevel);
            appender.stop();
        }
    }

    @Test void resolvesNamesAndUidsAggregatesAndReconcilesWholeAclIdempotently() throws Exception {
        var client = new FakeGrafanaClient();
        var parent = client.add(FOLDER, "root", "Kubernetes", "");
        var child = client.add(FOLDER, "prod", "Production", "root");
        var dashboard = client.add(DASHBOARD, "cpu", "CPU / Usage", "prod");
        var unrelated = client.add(DASHBOARD, "other", "CPU / Usage", "root");
        client.acls.put(dashboard, List.of(new GrafanaPermission(GrafanaPermission.Subject.ROLE, "Viewer", 1),
                new GrafanaPermission(GrafanaPermission.Subject.TEAM, "50", 4), GrafanaPermission.user(20, 2)));
        client.acls.put(unrelated, List.of(GrafanaPermission.user(20, 4)));
        var backend = new UnitSession(new GrafanaUnits("monitoring", GrafanaConfig.from(java.util.Map.of("endpoint", "https://grafana.test", "org-id", "1", "token", "test")), client));
        var named = state(access("alice", Map.of("folder", "Kubernetes/Production", "dashboard", "CPU / Usage"), "View"),
                access("alice", Map.of("dashboardUid", "cpu"), "Edit"), access("bob", Map.of("folderUid", "prod"), "Admin"));
        backend.preview(named);
        assertEquals(0, client.writes, "preparation must be read-only");
        backend.apply(named);
        assertEquals(List.of(GrafanaPermission.user(10, 2)), client.acls.get(dashboard));
        assertEquals(List.of(GrafanaPermission.user(20, 4)), client.acls.get(child));
        assertEquals(List.of(GrafanaPermission.user(20, 4)), client.acls.get(unrelated));
        assertTrue(client.acls.get(parent).isEmpty());
        int writes = client.writes;
        var uid = state(access("alice", Map.of("dashboardUid", "cpu"), "Edit"), access("bob", Map.of("folderUid", "prod"), "Admin"));
        backend.apply(uid);
        backend.apply(uid);
        assertEquals(writes, client.writes);
        backend.apply(PactState.empty());
        assertTrue(client.acls.get(dashboard).isEmpty());
        assertTrue(client.acls.get(child).isEmpty());
        assertEquals(List.of(GrafanaPermission.user(20, 4)), client.acls.get(unrelated));
        assertEquals(2, client.users.size());
    }

    @Test void failedAclReadDoesNotBlockOrRewriteIndependentFolder() throws Exception {
        var client = new FakeGrafanaClient();
        var first = client.add(FOLDER, "a", "A", "");
        var later = client.add(FOLDER, "z", "Z", "");
        var backend = new UnitSession(new GrafanaUnits("monitoring", GrafanaConfig.from(java.util.Map.of("endpoint", "https://grafana.test", "org-id", "1", "token", "test")), client));
        var desired = state(access("alice", Map.of("folderUid", "a"), "View"), access("bob", Map.of("folderUid", "z"), "Edit"));
        client.failedRead = later;
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(desired));
        assertEquals(1, client.writes);
        client.failedRead = null;
        backend.preview(desired);
        client.failedRead = later;
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(desired));
        assertEquals(1, client.writes);
        client.failedRead = null;
        var missing = assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("new-user", Map.of("folderUid", "a"), "View"))));
        assertFalse(missing.getMessage().isBlank());
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("dashboardUid", "absent"), "View"))));
        client.users.add(new GrafanaUser(30, "alice"));
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(desired));
        assertEquals(1, client.writes);
        assertEquals(List.of(GrafanaPermission.user(10, 1)), client.acls.get(first));
        assertTrue(client.acls.get(later).isEmpty());
    }

    @Test void rejectsAmbiguousPathsWrongParentTypesAndIncompleteOrCyclicCatalogs() throws Exception {
        var client = new FakeGrafanaClient();
        client.add(FOLDER, "a", "Same", "");
        client.add(FOLDER, "b", "Same", "");
        client.add(DASHBOARD, "d", "Title", "a");
        var backend = new UnitSession(new GrafanaUnits("monitoring", GrafanaConfig.from(java.util.Map.of("endpoint", "https://grafana.test", "org-id", "1", "token", "test")), client));
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folder", "Same"), "View"))));
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folderUid", "b", "dashboardUid", "d"), "View"))));
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folderUid", "d"), "View"))));
        client.add(DASHBOARD, "duplicate-title", "Title", "a");
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folderUid", "a", "dashboard", "Title"), "View"))));
        client.add(FOLDER, "orphan", "Orphan", "missing");
        client.add(FOLDER, "ancestor-first", "Child", "orphan");
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folderUid", "a"), "View"))));
        client.objects.removeLast();
        client.objects.removeLast();
        client.add(FOLDER, "cycle", "Cycle", "cycle");
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folderUid", "a"), "View"))));
        assertEquals(0, client.writes);
    }

    @Test void deletesDuplicateAclRepresentationsAndKeepsInstanceStateSeparate() throws Exception {
        var first = new FakeGrafanaClient();
        var second = new FakeGrafanaClient();
        var resource = first.add(FOLDER, "f", "F", "");
        second.add(FOLDER, "f", "F", "");
        first.acls.put(resource, List.of(GrafanaPermission.user(10, 1), GrafanaPermission.user(10, 1)));
        new UnitSession(new GrafanaUnits("monitoring", GrafanaConfig.from(java.util.Map.of("endpoint", "https://grafana.test", "org-id", "1", "token", "test")), first)).apply(state(access("alice", Map.of("folderUid", "f"), "View")));
        assertEquals(1, first.writes);
        assertEquals(0, second.writes);
        assertTrue(second.acls.get(resource).isEmpty());
    }

    @Test void rejectsIdentitiesAndWrongOrganizationAndCloseDoesNotMutate() throws Exception {
        var client = new FakeGrafanaClient();
        var backend = new UnitSession(new GrafanaUnits("monitoring", GrafanaConfig.from(java.util.Map.of("endpoint", "https://grafana.test", "org-id", "1", "token", "test")), client));
        var identities = new PactState(Set.of(), Set.of(new Identity("monitoring", "alice", true, null, null, null)));
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(identities));
        client.badOrganization = true;
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(state(access("alice", Map.of("folderUid", "a"), "View"))));
        backend.close();
        assertEquals(1, client.closes);
        assertEquals(0, client.writes);
    }
}
