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
package io.cryostat.reports;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.cryostat.security.rbac.RbacConfig;
import io.cryostat.security.rbac.RbacMode;
import io.cryostat.security.rbac.SecurityContextResolver;
import io.cryostat.security.rbac.UserAuthorizer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Plain unit tests for {@link AnalysisReportAggregator#isAuthorizedForJvmId(String, String)}, the
 * per-item namespace filter used by the multi-target {@code scrape(double)} endpoint to restrict
 * its Prometheus output to the slice of targets the caller is authorized to see. No Quarkus
 * bootstrap is required since this exercises a single package-private helper method with mocked
 * collaborators, matching {@code AuthorizationFilteredResponseFilterTest}'s convention.
 */
@ExtendWith(MockitoExtension.class)
class AnalysisReportAggregatorFilteringTest {

    AnalysisReportAggregator aggregator;

    SecurityContextResolver securityContextResolver;
    UserAuthorizer userAuthorizer;
    RbacConfig rbacConfig;

    @BeforeEach
    void setUp() {
        aggregator = new AnalysisReportAggregator();
        securityContextResolver = mock(SecurityContextResolver.class);
        userAuthorizer = mock(UserAuthorizer.class);
        rbacConfig = mock(RbacConfig.class);

        aggregator.securityContextResolver = securityContextResolver;
        aggregator.userAuthorizer = userAuthorizer;
        aggregator.rbacConfig = rbacConfig;
    }

    @Test
    void permissiveModeIsAuthorizedAndSkipsResolution() {
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);

        assertTrue(aggregator.isAuthorizedForJvmId("jvm-1", "token"));

        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }

    @Test
    void basicModeIsAuthorizedAndSkipsResolution() {
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);

        assertTrue(aggregator.isAuthorizedForJvmId("jvm-1", "token"));

        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }

    @Test
    void openshiftModeAuthorizedWhenPermissionGranted() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("team-a");
        when(userAuthorizer.isAuthorized("reports", "read", "team-a", "token")).thenReturn(true);

        assertTrue(aggregator.isAuthorizedForJvmId("jvm-1", "token"));
    }

    @Test
    void openshiftModeDeniedWhenPermissionDenied() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(securityContextResolver.resolveNamespace("jvm-2")).thenReturn("team-b");
        when(userAuthorizer.isAuthorized("reports", "read", "team-b", "token")).thenReturn(false);

        assertFalse(aggregator.isAuthorizedForJvmId("jvm-2", "token"));
    }
}
