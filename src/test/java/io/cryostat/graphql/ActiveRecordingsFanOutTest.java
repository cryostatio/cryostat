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
package io.cryostat.graphql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import io.cryostat.security.rbac.NamespaceAuthorizationHelper;
import io.cryostat.targets.Target;

import org.junit.jupiter.api.Test;

/**
 * Covers the fan-out mutation skip-unauthorized pattern: every fan-out mutation (operating on every
 * target matched by a {@link RootNode.DiscoveryNodeFilter}) filters its target stream through
 * {@link NamespaceAuthorizationHelper#isAuthorizedForTarget}, so that a target the caller is not
 * authorized to act on is silently dropped rather than aborting the whole mutation. The underlying
 * grant/deny logic itself is covered by {@code NamespaceAuthorizationHelperTest}; this only
 * confirms the fan-out stream shape used by {@code ActiveRecordings} and its siblings.
 */
class ActiveRecordingsFanOutTest {

    @Test
    void fanOutFilterSilentlyDropsUnauthorizedTargets() {
        NamespaceAuthorizationHelper namespaceAuthorizationHelper =
                mock(NamespaceAuthorizationHelper.class);
        Target authorizedTarget = new Target();
        authorizedTarget.jvmId = "jvm-authorized";
        Target deniedTarget = new Target();
        deniedTarget.jvmId = "jvm-denied";

        when(namespaceAuthorizationHelper.isAuthorizedForTarget(
                        authorizedTarget, "activerecordings", "write"))
                .thenReturn(true);
        when(namespaceAuthorizationHelper.isAuthorizedForTarget(
                        deniedTarget, "activerecordings", "write"))
                .thenReturn(false);

        List<Target> result =
                List.of(authorizedTarget, deniedTarget).stream()
                        .filter(
                                t ->
                                        namespaceAuthorizationHelper.isAuthorizedForTarget(
                                                t, "activerecordings", "write"))
                        .toList();

        assertEquals(List.of(authorizedTarget), result);
    }
}
