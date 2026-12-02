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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.cryostat.targets.Target;

import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Plain unit tests for {@link NamespaceAuthorizationHelper}, the shared per-namespace authorization
 * predicate used by aggregate listings and fan-out mutations across both REST and GraphQL. No
 * Quarkus bootstrap is required since this exercises a single CDI bean with mocked collaborators.
 */
@ExtendWith(MockitoExtension.class)
class NamespaceAuthorizationHelperTest {

    NamespaceAuthorizationHelper helper;

    RbacConfig rbacConfig;
    SecurityContextResolver securityContextResolver;
    UserAuthorizer userAuthorizer;
    RoutingContext routingContext;

    @BeforeEach
    void setUp() {
        helper = new NamespaceAuthorizationHelper();
        rbacConfig = mock(RbacConfig.class);
        securityContextResolver = mock(SecurityContextResolver.class);
        userAuthorizer = mock(UserAuthorizer.class);
        routingContext = mock(RoutingContext.class);

        helper.rbacConfig = rbacConfig;
        helper.securityContextResolver = securityContextResolver;
        helper.userAuthorizer = userAuthorizer;
        helper.routingContext = routingContext;
    }

    @Test
    void permissiveModeIsAuthorizedForJvmIdAndSkipsResolution() {
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);

        assertTrue(helper.isAuthorizedForJvmId("jvm-1", "reports", "read"));

        verifyNoInteractions(securityContextResolver, userAuthorizer, routingContext);
    }

    @Test
    void basicModeIsAuthorizedForJvmIdAndSkipsResolution() {
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);

        assertTrue(helper.isAuthorizedForJvmId("jvm-1", "reports", "read"));

        verifyNoInteractions(securityContextResolver, userAuthorizer, routingContext);
    }

    @Test
    void openshiftModeIsAuthorizedForJvmIdGranted() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("team-a");
        when(userAuthorizer.isAuthorized("reports", "read", "team-a", "token")).thenReturn(true);

        assertTrue(helper.isAuthorizedForJvmId("jvm-1", "reports", "read"));
    }

    @Test
    void openshiftModeIsAuthorizedForJvmIdDenied() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-2")).thenReturn("team-b");
        when(userAuthorizer.isAuthorized("reports", "read", "team-b", "token")).thenReturn(false);

        assertFalse(helper.isAuthorizedForJvmId("jvm-2", "reports", "read"));
    }

    @Test
    void permissiveModeIsAuthorizedForTargetAndSkipsResolution() {
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);
        Target target = new Target();
        target.jvmId = "jvm-1";

        assertTrue(helper.isAuthorizedForTarget(target, "activerecordings", "write"));

        verifyNoInteractions(securityContextResolver, userAuthorizer, routingContext);
    }

    @Test
    void openshiftModeIsAuthorizedForTargetUsesTargetJvmId() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        Target authorizedTarget = new Target();
        authorizedTarget.jvmId = "jvm-authorized";
        Target deniedTarget = new Target();
        deniedTarget.jvmId = "jvm-denied";

        when(securityContextResolver.resolveNamespace("jvm-authorized")).thenReturn("ns-a");
        when(securityContextResolver.resolveNamespace("jvm-denied")).thenReturn("ns-b");
        when(userAuthorizer.isAuthorized("activerecordings", "write", "ns-a", "token"))
                .thenReturn(true);
        when(userAuthorizer.isAuthorized("activerecordings", "write", "ns-b", "token"))
                .thenReturn(false);

        assertTrue(helper.isAuthorizedForTarget(authorizedTarget, "activerecordings", "write"));
        assertFalse(helper.isAuthorizedForTarget(deniedTarget, "activerecordings", "write"));
    }
}
