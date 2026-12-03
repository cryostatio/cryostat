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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;

import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Exercises {@link SsarAuthorizer#checkSsarPermission(String, String)}'s namespace-aware behaviour:
 * it must prefer the namespace resolved on {@link RbacRequestContext} (set by {@link
 * TargetScopedRequestFilter} for {@code @TargetScoped} endpoints) over the global installation
 * namespace, and it must key the {@link SsarDecisionCache} lookup on whichever namespace is
 * actually used — otherwise a decision cached for one namespace could be served for another.
 */
@ExtendWith(MockitoExtension.class)
class SsarAuthorizerTest {

    SsarAuthorizer authorizer;

    RbacConfig config;
    SsarClientCache ssarClientCache;
    SsarDecisionCache ssarDecisionCache;
    PermissionMapper permissionMapper;
    RbacRequestContext rbacRequestContext;

    static final PermissionMapper.K8sResourceVerb K8S =
            new PermissionMapper.K8sResourceVerb("activerecordings", "", "get");

    @BeforeEach
    void setUp() {
        authorizer = new SsarAuthorizer();
        config = mock(RbacConfig.class);
        ssarClientCache = mock(SsarClientCache.class);
        ssarDecisionCache = mock(SsarDecisionCache.class);
        permissionMapper = mock(PermissionMapper.class);
        rbacRequestContext = new RbacRequestContext();

        authorizer.log = Logger.getLogger(SsarAuthorizerTest.class);
        authorizer.config = config;
        authorizer.ssarClientCache = ssarClientCache;
        authorizer.ssarDecisionCache = ssarDecisionCache;
        authorizer.permissionMapper = permissionMapper;
        authorizer.rbacRequestContext = rbacRequestContext;

        when(permissionMapper.resolve("activerecordings:read")).thenReturn(Optional.of(K8S));
    }

    @SuppressWarnings("unchecked")
    private String capturedNamespaceArg() {
        ArgumentCaptor<String> namespaceCaptor = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(ssarDecisionCache)
                .get(
                        anyString(),
                        eq(K8S.resource()),
                        eq(K8S.subresource()),
                        eq(K8S.verb()),
                        namespaceCaptor.capture(),
                        any(Function.class));
        return namespaceCaptor.getValue();
    }

    @Test
    void usesResolvedNamespaceFromRbacRequestContextWhenPresent() {
        rbacRequestContext.setResolvedNamespace(Optional.of("team-a"));
        when(ssarDecisionCache.get(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(true);

        boolean allowed =
                authorizer
                        .checkSsarPermission("token", "activerecordings:read")
                        .await()
                        .atMost(Duration.ofSeconds(5));

        assertEquals(true, allowed);
        assertEquals("team-a", capturedNamespaceArg());
    }

    @Test
    void fallsBackToInstallationNamespaceWhenContextUnset() {
        when(config.namespace()).thenReturn(Optional.of("install-ns"));
        when(ssarDecisionCache.get(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(true);

        authorizer
                .checkSsarPermission("token", "activerecordings:read")
                .await()
                .atMost(Duration.ofSeconds(5));

        assertEquals("install-ns", capturedNamespaceArg());
    }

    @Test
    void cacheKeyDiffersBetweenDifferentResolvedNamespaces() {
        when(ssarDecisionCache.get(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(true);

        rbacRequestContext.setResolvedNamespace(Optional.of("team-a"));
        authorizer
                .checkSsarPermission("token", "activerecordings:read")
                .await()
                .atMost(Duration.ofSeconds(5));
        String firstNamespace = capturedNamespaceArg();

        rbacRequestContext.setResolvedNamespace(Optional.of("team-b"));
        authorizer
                .checkSsarPermission("token", "activerecordings:read")
                .await()
                .atMost(Duration.ofSeconds(5));
        ArgumentCaptor<String> namespaceCaptor = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(ssarDecisionCache, org.mockito.Mockito.times(2))
                .get(
                        anyString(),
                        eq(K8S.resource()),
                        eq(K8S.subresource()),
                        eq(K8S.verb()),
                        namespaceCaptor.capture(),
                        any());
        String secondNamespace = namespaceCaptor.getAllValues().get(1);

        assertEquals("team-a", firstNamespace);
        assertEquals("team-b", secondNamespace);
        assertNotEquals(firstNamespace, secondNamespace);
    }
}
