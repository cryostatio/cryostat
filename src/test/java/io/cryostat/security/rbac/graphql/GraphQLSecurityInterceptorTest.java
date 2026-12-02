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
package io.cryostat.security.rbac.graphql;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import io.cryostat.graphql.ActiveRecordings;
import io.cryostat.graphql.ArchivedRecordings;
import io.cryostat.graphql.TargetNodes;
import io.cryostat.recordings.ActiveRecording;
import io.cryostat.recordings.ActiveRecordings.Metadata;
import io.cryostat.recordings.ArchivedRecordings.ArchivedRecording;
import io.cryostat.security.rbac.RbacConfig;
import io.cryostat.security.rbac.RbacMode;
import io.cryostat.security.rbac.SecurityContextResolver;
import io.cryostat.security.rbac.SsarAuthorizer;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.targets.Target;

import io.quarkus.security.StringPermission;
import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.graphql.execution.event.InvokeInfo;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Exercises {@link GraphQLSecurityInterceptor} against real annotated resolver methods from the
 * production GraphQL classes (rather than fixture methods declared in this test), since SmallRye
 * GraphQL's schema builder treats any method with an {@code @Source}-annotated parameter as a
 * GraphQL field resolver regardless of its declaring class, and would fail the whole-classpath
 * schema build (triggered by ArchUnit's test discovery) if such a method were added to a test
 * class.
 */
@ExtendWith(MockitoExtension.class)
class GraphQLSecurityInterceptorTest {

    GraphQLSecurityInterceptor interceptor;

    RbacConfig rbacConfig;
    SecurityIdentity securityIdentity;
    SecurityContextResolver securityContextResolver;
    UserAuthorizer userAuthorizer;
    RoutingContext routingContext;

    @BeforeEach
    void setUp() {
        interceptor = new GraphQLSecurityInterceptor();
        rbacConfig = mock(RbacConfig.class);
        securityIdentity = mock(SecurityIdentity.class);
        securityContextResolver = mock(SecurityContextResolver.class);
        userAuthorizer = mock(UserAuthorizer.class);
        routingContext = mock(RoutingContext.class);

        interceptor.rbacConfig = rbacConfig;
        interceptor.securityIdentity = securityIdentity;
        interceptor.securityContextResolver = securityContextResolver;
        interceptor.userAuthorizer = userAuthorizer;
        interceptor.routingContext = routingContext;
        interceptor.logger = Logger.getLogger(GraphQLSecurityInterceptorTest.class);
    }

    private void stubFlatCheck(boolean allowed) {
        when(securityIdentity.checkPermission(any(StringPermission.class)))
                .thenReturn(Uni.createFrom().item(allowed));
    }

    private static Method method(Class<?> owner, String name, Class<?>... paramTypes)
            throws NoSuchMethodException {
        return owner.getDeclaredMethod(name, paramTypes);
    }

    @SuppressWarnings("unchecked")
    private static <T> T invokePrivate(
            Object target, String name, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = GraphQLSecurityInterceptor.class.getDeclaredMethod(name, paramTypes);
        m.setAccessible(true);
        return (T) m.invoke(target, args);
    }

    private static ArchivedRecording archivedRecording(String jvmId) {
        return new ArchivedRecording(
                jvmId, "name", "download", "report", new Metadata(Map.of()), 1L, 0L);
    }

    @Test
    void permissiveModeIsNoOp() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {null});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verifyNoInteractions(
                securityIdentity, userAuthorizer, securityContextResolver, routingContext);
    }

    @Test
    void noOpWhenMethodHasNoAnnotations() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);
        Method m = method(Object.class, "hashCode");
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verifyNoInteractions(
                securityIdentity, userAuthorizer, securityContextResolver, routingContext);
    }

    @Test
    void flatPermissionGrantedProceeds() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);
        stubFlatCheck(true);
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {null});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));
    }

    @Test
    void flatPermissionDeniedThrows() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);
        stubFlatCheck(false);
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {null});

        assertThrows(GraphQLException.class, () -> interceptor.beforeInvoke(info));
    }

    @Test
    void namespaceScopedSkippedOutsideOpenshift() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);
        stubFlatCheck(true);
        ArchivedRecording recording = archivedRecording("jvm-1");
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verifyNoInteractions(securityContextResolver, userAuthorizer, routingContext);
    }

    @Test
    void loneRequiresPermissionUsesOnlyFlatCheckInOpenshiftMode() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        stubFlatCheck(true);
        Method m =
                method(
                        ArchivedRecordings.class,
                        "listArchivedRecordings",
                        ArchivedRecordings.ArchivedRecordingsFilter.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {null});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verify(securityIdentity).checkPermission(any(StringPermission.class));
        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }

    @Test
    void namespaceScopedSkipsFlatCheckInOpenshiftMode() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("ns");
        when(userAuthorizer.isAuthorized("archivedrecordings", "delete", "ns", "token"))
                .thenReturn(true);
        ArchivedRecording recording = archivedRecording("jvm-1");
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verifyNoInteractions(securityIdentity);
    }

    @Test
    void namespaceScopedNoOpWhenRawTokenBlank() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("   ");
        ArchivedRecording recording = archivedRecording("jvm-1");
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verifyNoInteractions(securityContextResolver, userAuthorizer, securityIdentity);
    }

    @Test
    void namespaceScopedResolvesJvmIdFromDirectTargetSource() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("team-a");
        when(userAuthorizer.isAuthorized("activerecordings", "write", "team-a", "token"))
                .thenReturn(true);
        Target target = new Target();
        target.jvmId = "jvm-1";
        Method m =
                method(
                        ActiveRecordings.class,
                        "doStartRecording",
                        Target.class,
                        ActiveRecordings.RecordingSettings.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {target, null});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verify(securityContextResolver).resolveNamespace("jvm-1");
        verifyNoInteractions(securityIdentity);
    }

    @Test
    void namespaceScopedResolvesJvmIdFromTargetField() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-2")).thenReturn("team-b");
        when(userAuthorizer.isAuthorized("activerecordings", "write", "team-b", "token"))
                .thenReturn(true);
        Target target = new Target();
        target.jvmId = "jvm-2";
        ActiveRecording recording = new ActiveRecording();
        recording.target = target;
        Method m = method(ActiveRecordings.class, "doStop", ActiveRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verify(securityContextResolver).resolveNamespace("jvm-2");
        verifyNoInteractions(securityIdentity);
    }

    @Test
    void namespaceScopedResolvesJvmIdFromAccessorMethod() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-3")).thenReturn("team-c");
        when(userAuthorizer.isAuthorized("archivedrecordings", "delete", "team-c", "token"))
                .thenReturn(true);
        ArchivedRecording recording = archivedRecording("jvm-3");
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verify(securityContextResolver).resolveNamespace("jvm-3");
        verifyNoInteractions(securityIdentity);
    }

    @Test
    void namespaceScopedThrowsWhenDenied() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("team-a");
        when(userAuthorizer.isAuthorized("archivedrecordings", "delete", "team-a", "token"))
                .thenReturn(false);
        ArchivedRecording recording = archivedRecording("jvm-1");
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});

        assertThrows(GraphQLException.class, () -> interceptor.beforeInvoke(info));

        verifyNoInteractions(securityIdentity);
    }

    @Test
    void namespaceScopedAllPermissionsMustPass() throws Exception {
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("ns");
        when(userAuthorizer.isAuthorized("activerecordings", "read", "ns", "token"))
                .thenReturn(true);
        when(userAuthorizer.isAuthorized("archivedrecordings", "write", "ns", "token"))
                .thenReturn(false);
        Target target = new Target();
        target.jvmId = "jvm-1";
        ActiveRecording recording = new ActiveRecording();
        recording.target = target;
        Method m = method(ActiveRecordings.class, "doArchive", ActiveRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});

        assertThrows(GraphQLException.class, () -> interceptor.beforeInvoke(info));

        verifyNoInteractions(securityIdentity);
    }

    @Test
    void findSourceJvmIdReturnsNullWhenMethodHasNoSourceParam() throws Exception {
        Method m =
                method(
                        ArchivedRecordings.class,
                        "listArchivedRecordings",
                        ArchivedRecordings.ArchivedRecordingsFilter.class);

        String jvmId =
                invokePrivate(
                        interceptor,
                        "findSourceJvmId",
                        new Class<?>[] {Method.class, Object[].class},
                        m,
                        new Object[] {null});

        assertNull(jvmId);
    }

    @Test
    void enforceNamespaceScopedFailsClosedToInstallationNamespaceWhenNoSourceArg()
            throws Exception {
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace()).thenReturn("install-ns");
        when(userAuthorizer.isAuthorized("archivedrecordings", "delete", "install-ns", "token"))
                .thenReturn(true);
        Method noSourceMethod =
                method(
                        ArchivedRecordings.class,
                        "listArchivedRecordings",
                        ArchivedRecordings.ArchivedRecordingsFilter.class);
        InvokeInfo info = new InvokeInfo(null, noSourceMethod, new Object[] {null});

        assertDoesNotThrow(
                () ->
                        invokePrivate(
                                interceptor,
                                "enforceNamespaceScoped",
                                new Class<?>[] {InvokeInfo.class, Method.class, List.class},
                                info,
                                noSourceMethod,
                                List.of("archivedrecordings:delete")));

        verify(securityContextResolver).resolveNamespace();
        verify(securityContextResolver, never()).resolveNamespace(anyString());
    }

    @Test
    void enforceNamespaceScopedSkipsMalformedPermissionString() throws Exception {
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        ArchivedRecording recording = archivedRecording("jvm-1");
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {recording});
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("ns");

        assertDoesNotThrow(
                () ->
                        invokePrivate(
                                interceptor,
                                "enforceNamespaceScoped",
                                new Class<?>[] {InvokeInfo.class, Method.class, List.class},
                                info,
                                m,
                                List.of("malformed-permission")));

        verifyNoInteractions(userAuthorizer);
    }

    @Test
    void enforceNamespaceScopedDeniesWhenPermissionsListIsEmpty() throws Exception {
        Method m = method(ArchivedRecordings.class, "doDelete", ArchivedRecording.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {null});

        Exception thrown =
                assertThrows(
                        Exception.class,
                        () ->
                                invokePrivate(
                                        interceptor,
                                        "enforceNamespaceScoped",
                                        new Class<?>[] {InvokeInfo.class, Method.class, List.class},
                                        info,
                                        m,
                                        List.of()));
        assertTrue(thrown.getCause() instanceof GraphQLException);

        verifyNoInteractions(securityContextResolver, userAuthorizer, routingContext);
    }

    @Test
    void namespaceScopedReusesFullRequiresPermissionSetIncludingTargetsRead() throws Exception {
        // TargetNodes.activeRecordings previously had @NamespaceScoped(permissions =
        // {"activerecordings:read"}), dropping "targets:read" from its @RequiresPermission
        // ({"targets:read", "activerecordings:read"}). @NamespaceScoped is now a marker that
        // reuses the full @RequiresPermission set, so both permissions must now be checked.
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("ns");
        when(userAuthorizer.isAuthorized("targets", "read", "ns", "token")).thenReturn(true);
        when(userAuthorizer.isAuthorized("activerecordings", "read", "ns", "token"))
                .thenReturn(true);
        Target target = new Target();
        target.jvmId = "jvm-1";
        Method m =
                method(
                        TargetNodes.class,
                        "activeRecordings",
                        Target.class,
                        ActiveRecordings.ActiveRecordingsFilter.class);
        InvokeInfo info = new InvokeInfo(null, m, new Object[] {target, null});

        assertDoesNotThrow(() -> interceptor.beforeInvoke(info));

        verify(userAuthorizer).isAuthorized("targets", "read", "ns", "token");
        verify(userAuthorizer).isAuthorized("activerecordings", "read", "ns", "token");
        verifyNoInteractions(securityIdentity);
    }
}
