/*
 * Copyright The Cryostat Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.cryostat.security.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import io.cryostat.discovery.DiscoveryNode;
import io.cryostat.discovery.KubeEndpointSlicesDiscovery;
import io.cryostat.targets.Target;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(SecurityContextResolverTest.InstallationNamespaceProfile.class)
class SecurityContextResolverTest {

    static final String INSTALLATION_NAMESPACE = "cryostat-install";

    public static class InstallationNamespaceProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("cryostat.security.rbac.namespace", INSTALLATION_NAMESPACE);
        }
    }

    @Inject SecurityContextResolver resolver;
    @Inject EntityManager entityManager;

    @AfterEach
    @Transactional
    void cleanup() {
        Target.deleteAll();
        DiscoveryNode.deleteAll();
    }

    @Transactional
    Target createTargetWithNamespace(String jvmId, String namespace) {
        DiscoveryNode node = new DiscoveryNode();
        node.name = "service:jmx:rmi:///jndi/rmi://localhost:0/" + jvmId;
        node.nodeType = "JVM";
        node.labels = Map.of(KubeEndpointSlicesDiscovery.DISCOVERY_NAMESPACE_LABEL_KEY, namespace);
        node.persist();
        entityManager.flush();

        Target target = new Target();
        target.alias = jvmId;
        target.jvmId = jvmId;
        target.connectUrl = URI.create(node.name);
        target.labels = Map.of();
        target.annotations = new Target.Annotations();
        target.discoveryNode = node;
        node.target = target;
        target.persist();
        entityManager.flush();

        return target;
    }

    @Transactional
    void deleteTargetOnly(UUID targetId) {
        Target managed = Target.findById(targetId);
        if (managed != null) {
            managed.delete();
            entityManager.flush();
            entityManager.clear();
        }
    }

    @Test
    void blankJvmIdReturnsInstallationNamespaceImmediately() {
        assertEquals(INSTALLATION_NAMESPACE, resolver.resolveNamespace((String) null));
        assertEquals(INSTALLATION_NAMESPACE, resolver.resolveNamespace(""));
        assertEquals(INSTALLATION_NAMESPACE, resolver.resolveNamespace("   "));
    }

    @Test
    void noArgOverloadReturnsInstallationNamespace() {
        assertEquals(INSTALLATION_NAMESPACE, resolver.resolveNamespace());
    }

    @Test
    void unknownJvmIdFallsBackToInstallationNamespace() {
        assertEquals(
                INSTALLATION_NAMESPACE, resolver.resolveNamespace("jvm-id-that-never-existed"));
    }

    @Test
    void liveTargetNamespaceIsUsed() {
        String jvmId = "live-" + UUID.randomUUID();
        createTargetWithNamespace(jvmId, "team-a");

        assertEquals("team-a", resolver.resolveNamespace(jvmId));
    }

    @Test
    void enversFallbackIsUsedForDeletedTarget() {
        String jvmId = "deleted-" + UUID.randomUUID();
        Target target = createTargetWithNamespace(jvmId, "team-b");
        UUID targetId = target.id;

        // sanity check: live lookup works before deletion
        assertEquals("team-b", resolver.resolveNamespace(jvmId));

        deleteTargetOnly(targetId);

        assertNull(Target.findById(targetId), "target should no longer be live");
        assertEquals(
                "team-b",
                resolver.resolveNamespace(jvmId),
                "namespace should be recovered from the Envers audit trail");
    }

    @Test
    void deletedTargetWithNoRecordedNamespaceFallsBackToInstallationNamespace() {
        String jvmId = "deleted-no-ns-" + UUID.randomUUID();
        Target target = createTargetNoNamespace(jvmId);
        UUID targetId = target.id;

        deleteTargetOnly(targetId);

        assertEquals(INSTALLATION_NAMESPACE, resolver.resolveNamespace(jvmId));
    }

    @Test
    void nullTargetIdReturnsInstallationNamespaceImmediately() {
        assertEquals(INSTALLATION_NAMESPACE, resolver.resolveNamespaceByTargetId(null));
    }

    @Test
    void unknownTargetIdFallsBackToInstallationNamespace() {
        assertEquals(
                INSTALLATION_NAMESPACE, resolver.resolveNamespaceByTargetId(UUID.randomUUID()));
    }

    @Test
    void liveTargetNamespaceIsUsedByTargetId() {
        String jvmId = "live-by-id-" + UUID.randomUUID();
        Target target = createTargetWithNamespace(jvmId, "team-a");

        assertEquals("team-a", resolver.resolveNamespaceByTargetId(target.id));
    }

    @Test
    void enversFallbackIsUsedForDeletedTargetByTargetId() {
        String jvmId = "deleted-by-id-" + UUID.randomUUID();
        Target target = createTargetWithNamespace(jvmId, "team-b");
        UUID targetId = target.id;

        assertEquals("team-b", resolver.resolveNamespaceByTargetId(targetId));

        deleteTargetOnly(targetId);

        assertNull(Target.findById(targetId), "target should no longer be live");
        assertEquals(
                "team-b",
                resolver.resolveNamespaceByTargetId(targetId),
                "namespace should be recovered from the Envers audit trail");
    }

    @Test
    void deletedTargetByTargetIdWithNoRecordedNamespaceFallsBackToInstallationNamespace() {
        String jvmId = "deleted-by-id-no-ns-" + UUID.randomUUID();
        Target target = createTargetNoNamespace(jvmId);
        UUID targetId = target.id;

        deleteTargetOnly(targetId);

        assertEquals(INSTALLATION_NAMESPACE, resolver.resolveNamespaceByTargetId(targetId));
    }

    @Transactional
    Target createTargetNoNamespace(String jvmId) {
        DiscoveryNode node = new DiscoveryNode();
        node.name = "service:jmx:rmi:///jndi/rmi://localhost:0/" + jvmId;
        node.nodeType = "JVM";
        node.labels = Map.of();
        node.persist();
        entityManager.flush();

        Target target = new Target();
        target.alias = jvmId;
        target.jvmId = jvmId;
        target.connectUrl = URI.create(node.name);
        target.labels = Map.of();
        target.annotations = new Target.Annotations();
        target.discoveryNode = node;
        node.target = target;
        target.persist();
        entityManager.flush();

        return target;
    }
}
