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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TargetScopedRequestFilterTest {

    @TargetScoped(permissions = {"activerecordings:read"})
    static void annotatedFixtureMethod() {}

    @TargetScoped(
            permissions = {"activerecordings:write"},
            pathParam = "customParam")
    static void customParamFixtureMethod() {}

    static void unannotatedFixtureMethod() {}

    TargetScopedRequestFilter filter;

    UserAuthorizer userAuthorizer;
    SecurityContextResolver securityContextResolver;
    RoutingContext routingContext;
    RbacConfig rbacConfig;
    ResourceInfo resourceInfo;
    ContainerRequestContext requestContext;
    UriInfo uriInfo;
    MultivaluedMap<String, String> pathParameters;

    @BeforeEach
    void setUp() {
        filter = new TargetScopedRequestFilter();
        userAuthorizer = mock(UserAuthorizer.class);
        securityContextResolver = mock(SecurityContextResolver.class);
        routingContext = mock(RoutingContext.class);
        rbacConfig = mock(RbacConfig.class);
        resourceInfo = mock(ResourceInfo.class);
        requestContext = mock(ContainerRequestContext.class);
        uriInfo = mock(UriInfo.class);
        pathParameters = new MultivaluedHashMap<>();

        filter.userAuthorizer = userAuthorizer;
        filter.securityContextResolver = securityContextResolver;
        filter.routingContext = routingContext;
        filter.rbacConfig = rbacConfig;
        filter.resourceInfo = resourceInfo;
        filter.logger = Logger.getLogger(TargetScopedRequestFilterTest.class);
    }

    private Method annotatedMethod() throws NoSuchMethodException {
        return TargetScopedRequestFilterTest.class.getDeclaredMethod("annotatedFixtureMethod");
    }

    private Method customParamMethod() throws NoSuchMethodException {
        return TargetScopedRequestFilterTest.class.getDeclaredMethod("customParamFixtureMethod");
    }

    private Method unannotatedMethod() throws NoSuchMethodException {
        return TargetScopedRequestFilterTest.class.getDeclaredMethod("unannotatedFixtureMethod");
    }

    private void stubUriInfo() {
        when(requestContext.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPathParameters()).thenReturn(pathParameters);
    }

    @Test
    void noOpWhenResourceMethodIsNull() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(null);

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verifyNoInteractions(rbacConfig, userAuthorizer, securityContextResolver);
    }

    @Test
    void noOpWhenMethodNotAnnotated() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(unannotatedMethod());

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verifyNoInteractions(rbacConfig, userAuthorizer, securityContextResolver);
    }

    @Test
    void permissiveModeIsNoOpAndSkipsAllResolution() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verifyNoInteractions(routingContext, securityContextResolver, userAuthorizer);
    }

    @Test
    void basicModePerformsFlatCheckWithoutNamespaceResolution() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);

        filter.filter(requestContext);

        verify(userAuthorizer).assertAuthorized("activerecordings", "read");
        verify(requestContext, never()).abortWith(any());
        verifyNoInteractions(routingContext, securityContextResolver);
    }

    @Test
    void basicModeAbortsWith403WhenFlatCheckDenied() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);
        org.mockito.Mockito.doThrow(new jakarta.ws.rs.ForbiddenException("activerecordings:read"))
                .when(userAuthorizer)
                .assertAuthorized("activerecordings", "read");

        filter.filter(requestContext);

        var captor = org.mockito.ArgumentCaptor.forClass(Response.class);
        verify(requestContext).abortWith(captor.capture());
        org.junit.jupiter.api.Assertions.assertEquals(403, captor.getValue().getStatus());
        verifyNoInteractions(routingContext, securityContextResolver);
    }

    @Test
    void basicModeAllPermissionsMustPassForRequestToProceed() throws Exception {
        Method twoPermissionsMethod =
                TwoPermissionsHolder.class.getDeclaredMethod("twoPermissionsMethod");
        when(resourceInfo.getResourceMethod()).thenReturn(twoPermissionsMethod);
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);
        org.mockito.Mockito.doNothing().when(userAuthorizer).assertAuthorized("targets", "read");
        org.mockito.Mockito.doThrow(new jakarta.ws.rs.ForbiddenException("activerecordings:read"))
                .when(userAuthorizer)
                .assertAuthorized("activerecordings", "read");

        filter.filter(requestContext);

        verify(userAuthorizer).assertAuthorized("targets", "read");
        verify(userAuthorizer).assertAuthorized("activerecordings", "read");
        verify(requestContext).abortWith(any());
    }

    @Test
    void noOpWhenRawTokenIsBlank() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("   ");

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }

    @Test
    void noOpWhenPathParamIsMissingOrBlank() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        // "jvmId" path parameter intentionally absent from pathParameters

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }

    @Test
    void abortsWith403WhenPermissionDenied() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        pathParameters.putSingle("jvmId", "jvm-1");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("team-a");
        when(userAuthorizer.isAuthorized("activerecordings", "read", "team-a", "token"))
                .thenReturn(false);

        filter.filter(requestContext);

        var captor = org.mockito.ArgumentCaptor.forClass(Response.class);
        verify(requestContext).abortWith(captor.capture());
        org.junit.jupiter.api.Assertions.assertEquals(403, captor.getValue().getStatus());
    }

    @Test
    void passesThroughUnmodifiedWhenPermissionGranted() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        pathParameters.putSingle("jvmId", "jvm-1");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("team-a");
        when(userAuthorizer.isAuthorized("activerecordings", "read", "team-a", "token"))
                .thenReturn(true);

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
    }

    @Test
    void allPermissionsMustPassForRequestToProceed() throws Exception {
        Method twoPermissionsMethod =
                TwoPermissionsHolder.class.getDeclaredMethod("twoPermissionsMethod");
        when(resourceInfo.getResourceMethod()).thenReturn(twoPermissionsMethod);
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        pathParameters.putSingle("jvmId", "jvm-1");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("ns");
        when(userAuthorizer.isAuthorized(eq("targets"), eq("read"), eq("ns"), anyString()))
                .thenReturn(true);
        when(userAuthorizer.isAuthorized(eq("activerecordings"), eq("read"), eq("ns"), anyString()))
                .thenReturn(false);

        filter.filter(requestContext);

        verify(requestContext).abortWith(any());
    }

    static class TwoPermissionsHolder {
        @TargetScoped(permissions = {"targets:read", "activerecordings:read"})
        static void twoPermissionsMethod() {}
    }

    @Test
    void usesConfiguredPathParamName() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(customParamMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        pathParameters.putSingle("customParam", "jvm-custom");
        when(securityContextResolver.resolveNamespace("jvm-custom")).thenReturn("team-b");
        when(userAuthorizer.isAuthorized("activerecordings", "write", "team-b", "token"))
                .thenReturn(true);

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verify(securityContextResolver).resolveNamespace("jvm-custom");
    }

    @TargetScoped(
            permissions = {"credentials:read"},
            pathParam = "targetId",
            pathParamType = TargetScoped.PathParamType.TARGET_ID)
    static void targetIdFixtureMethod() {}

    private Method targetIdMethod() throws NoSuchMethodException {
        return TargetScopedRequestFilterTest.class.getDeclaredMethod("targetIdFixtureMethod");
    }

    @Test
    void resolvesNamespaceByTargetIdWhenPathParamTypeIsTargetId() throws Exception {
        java.util.UUID targetId = java.util.UUID.randomUUID();
        when(resourceInfo.getResourceMethod()).thenReturn(targetIdMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        pathParameters.putSingle("targetId", targetId.toString());
        when(securityContextResolver.resolveNamespaceByTargetId(targetId)).thenReturn("team-c");
        when(userAuthorizer.isAuthorized("credentials", "read", "team-c", "token"))
                .thenReturn(true);

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verify(securityContextResolver).resolveNamespaceByTargetId(targetId);
        verify(securityContextResolver, never()).resolveNamespace(anyString());
    }

    @Test
    void abortsWith403WhenTargetIdPermissionDenied() throws Exception {
        java.util.UUID targetId = java.util.UUID.randomUUID();
        when(resourceInfo.getResourceMethod()).thenReturn(targetIdMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        pathParameters.putSingle("targetId", targetId.toString());
        when(securityContextResolver.resolveNamespaceByTargetId(targetId)).thenReturn("team-c");
        when(userAuthorizer.isAuthorized("credentials", "read", "team-c", "token"))
                .thenReturn(false);

        filter.filter(requestContext);

        verify(requestContext).abortWith(any());
    }

    @Test
    void noOpWhenTargetIdPathParamIsNotAValidUuid() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(targetIdMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        stubUriInfo();
        pathParameters.putSingle("targetId", "not-a-uuid");

        filter.filter(requestContext);

        verify(requestContext, never()).abortWith(any());
        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }
}
