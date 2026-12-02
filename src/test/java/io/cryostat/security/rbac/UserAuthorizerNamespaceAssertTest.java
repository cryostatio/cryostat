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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;

import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Plain unit tests for {@link UserAuthorizer#assertAuthorized(String, String, String, String)}, the
 * namespace-scoped overload used by in-handler checks for single-resource endpoints whose
 * identifier (e.g. an encoded storage key) must be decoded before a namespace can be resolved — see
 * {@code HeapDumpEndpoint}, {@code ThreadDumpEndpoint}, {@code UnifiedLogDownload}, {@code
 * ArchivedRecordings}, {@code Reports}, and {@code ActiveRecordingsDownload}.
 */
@ExtendWith(MockitoExtension.class)
class UserAuthorizerNamespaceAssertTest {

    UserAuthorizer authorizer;

    RbacConfig rbacConfig;
    PermissionMapper permissionMapper;
    SsarDecisionCache ssarDecisionCache;
    SsarClientCache ssarClientCache;

    @BeforeEach
    void setUp() {
        authorizer = new UserAuthorizer();
        rbacConfig = mock(RbacConfig.class);
        permissionMapper = mock(PermissionMapper.class);
        ssarDecisionCache = mock(SsarDecisionCache.class);
        ssarClientCache = mock(SsarClientCache.class);

        authorizer.rbacConfig = rbacConfig;
        authorizer.permissionMapper = permissionMapper;
        authorizer.ssarDecisionCache = ssarDecisionCache;
        authorizer.ssarClientCache = ssarClientCache;
    }

    @Test
    void noOpOutsideOpenshiftMode() {
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);

        assertDoesNotThrow(
                () -> authorizer.assertAuthorized("archivedrecordings", "read", "ns-a", "token"));

        verifyNoInteractions(permissionMapper, ssarDecisionCache, ssarClientCache);
    }

    @Test
    void basicModeIsAlsoANoOp() {
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);

        assertDoesNotThrow(
                () -> authorizer.assertAuthorized("archivedrecordings", "read", "ns-a", "token"));

        verifyNoInteractions(permissionMapper, ssarDecisionCache, ssarClientCache);
    }

    @Test
    void throwsForbiddenWhenPermissionDoesNotMapToAK8sVerb() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(permissionMapper.resolve("archivedrecordings:read")).thenReturn(Optional.empty());

        assertThrows(
                ForbiddenException.class,
                () -> authorizer.assertAuthorized("archivedrecordings", "read", "ns-a", "token"));
    }

    @Test
    void throwsForbiddenWhenSsarDenied() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(permissionMapper.resolve("archivedrecordings:read"))
                .thenReturn(Optional.of(new PermissionMapper.K8sResourceVerb("pods", "", "get")));
        when(ssarDecisionCache.get(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(false);

        assertThrows(
                ForbiddenException.class,
                () -> authorizer.assertAuthorized("archivedrecordings", "read", "ns-a", "token"));
    }

    @Test
    void doesNotThrowWhenSsarGranted() {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(permissionMapper.resolve("archivedrecordings:read"))
                .thenReturn(Optional.of(new PermissionMapper.K8sResourceVerb("pods", "", "get")));
        when(ssarDecisionCache.get(
                        anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(true);

        assertDoesNotThrow(
                () -> authorizer.assertAuthorized("archivedrecordings", "read", "ns-a", "token"));
    }
}
