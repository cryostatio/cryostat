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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.net.URI;
import java.util.Collection;
import java.util.List;

import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AuthorizationFilteredResponseFilterTest {

    static class Item {
        final String jvmId;

        Item(String jvmId) {
            this.jvmId = jvmId;
        }

        public String getJvmId() {
            return jvmId;
        }
    }

    @AuthorizationFiltered(
            permissions = {"archivedrecordings:read"},
            jvmIdAccessorName = "getJvmId",
            jvmIdAccessorType = AccessorType.METHOD)
    static void annotatedFixtureMethod() {}

    static void unannotatedFixtureMethod() {}

    AuthorizationFilteredResponseFilter filter;

    UserAuthorizer userAuthorizer;
    SecurityContextResolver securityContextResolver;
    RoutingContext routingContext;
    RbacConfig rbacConfig;
    ResourceInfo resourceInfo;
    ContainerRequestContext requestContext;
    ContainerResponseContext responseContext;

    @BeforeEach
    void setUp() {
        filter = new AuthorizationFilteredResponseFilter();
        userAuthorizer = mock(UserAuthorizer.class);
        securityContextResolver = mock(SecurityContextResolver.class);
        routingContext = mock(RoutingContext.class);
        rbacConfig = mock(RbacConfig.class);
        resourceInfo = mock(ResourceInfo.class);
        requestContext = mock(ContainerRequestContext.class);
        responseContext = mock(ContainerResponseContext.class);

        filter.userAuthorizer = userAuthorizer;
        filter.securityContextResolver = securityContextResolver;
        filter.routingContext = routingContext;
        filter.rbacConfig = rbacConfig;
        filter.resourceInfo = resourceInfo;
        filter.logger = Logger.getLogger(AuthorizationFilteredResponseFilterTest.class);

        UriInfo uriInfo = mock(UriInfo.class);
        when(requestContext.getMethod()).thenReturn("GET");
        when(requestContext.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost/test"));
    }

    private Method annotatedMethod() throws NoSuchMethodException {
        return AuthorizationFilteredResponseFilterTest.class.getDeclaredMethod(
                "annotatedFixtureMethod");
    }

    private Method unannotatedMethod() throws NoSuchMethodException {
        return AuthorizationFilteredResponseFilterTest.class.getDeclaredMethod(
                "unannotatedFixtureMethod");
    }

    @Test
    void noOpWhenResourceMethodIsNull() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(null);

        filter.filter(requestContext, responseContext);

        verify(responseContext, never()).setEntity(any());
        verifyNoInteractions(rbacConfig, userAuthorizer, securityContextResolver);
    }

    @Test
    void noOpWhenMethodNotAnnotated() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(unannotatedMethod());

        filter.filter(requestContext, responseContext);

        verify(responseContext, never()).setEntity(any());
        verifyNoInteractions(rbacConfig, userAuthorizer, securityContextResolver);
    }

    @Test
    void permissiveModeIsNoOpAndSkipsAllResolution() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);

        filter.filter(requestContext, responseContext);

        verify(responseContext, never()).setEntity(any());
        verifyNoInteractions(routingContext, securityContextResolver, userAuthorizer);
    }

    @Test
    void basicModeIsNoOpAndSkipsAllResolution() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);

        filter.filter(requestContext, responseContext);

        verify(responseContext, never()).setEntity(any());
        verifyNoInteractions(routingContext, securityContextResolver, userAuthorizer);
    }

    @Test
    void noOpWhenRawTokenIsBlank() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("  ");

        filter.filter(requestContext, responseContext);

        verify(responseContext, never()).setEntity(any());
        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }

    @Test
    void noOpWhenEntityIsNotACollection() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");
        when(responseContext.getEntity()).thenReturn("not-a-collection");

        filter.filter(requestContext, responseContext);

        verify(responseContext, never()).setEntity(any());
        verifyNoInteractions(securityContextResolver, userAuthorizer);
    }

    @Test
    void unauthorizedItemsAreFilteredOutAndAuthorizedItemsAreKept() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");

        Item allowed = new Item("jvm-allowed");
        Item denied = new Item("jvm-denied");
        when(responseContext.getEntity()).thenReturn(List.of(allowed, denied));

        when(securityContextResolver.resolveNamespace("jvm-allowed")).thenReturn("team-a");
        when(securityContextResolver.resolveNamespace("jvm-denied")).thenReturn("team-b");

        when(userAuthorizer.isAuthorized("archivedrecordings", "read", "team-a", "token"))
                .thenReturn(true);
        when(userAuthorizer.isAuthorized("archivedrecordings", "read", "team-b", "token"))
                .thenReturn(false);

        filter.filter(requestContext, responseContext);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Object>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(responseContext).setEntity(captor.capture());
        assertEquals(List.of(allowed), captor.getValue());
    }

    @Test
    void allPermissionsMustPassForItemToBeKept() throws Exception {
        Method twoPermissionsMethod =
                TwoPermissionsHolder.class.getDeclaredMethod("twoPermissionsMethod");
        when(resourceInfo.getResourceMethod()).thenReturn(twoPermissionsMethod);
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");

        Item item = new Item("jvm-1");
        when(responseContext.getEntity()).thenReturn(List.of(item));
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("ns");
        when(userAuthorizer.isAuthorized(eq("targets"), eq("read"), eq("ns"), anyString()))
                .thenReturn(true);
        when(userAuthorizer.isAuthorized(eq("discoverynodes"), eq("read"), eq("ns"), anyString()))
                .thenReturn(false);

        filter.filter(requestContext, responseContext);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Object>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(responseContext).setEntity(captor.capture());
        assertEquals(List.of(), captor.getValue());
    }

    static class TwoPermissionsHolder {
        @AuthorizationFiltered(
                permissions = {"targets:read", "discoverynodes:read"},
                jvmIdAccessorName = "getJvmId",
                jvmIdAccessorType = AccessorType.METHOD)
        static void twoPermissionsMethod() {}
    }

    @Test
    void itemWhoseEntityReferenceIsUnchangedWhenAllAuthorized() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        when(routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN)).thenReturn("token");

        Item allowed = new Item("jvm-allowed");
        when(responseContext.getEntity()).thenReturn(List.of(allowed));
        when(securityContextResolver.resolveNamespace("jvm-allowed")).thenReturn("team-a");
        when(userAuthorizer.isAuthorized("archivedrecordings", "read", "team-a", "token"))
                .thenReturn(true);

        filter.filter(requestContext, responseContext);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Object>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(responseContext).setEntity(captor.capture());
        assertSame(allowed, captor.getValue().iterator().next());
    }
}
