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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.UUID;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TargetScopedRequestFilterTest {

    @TargetScoped
    static void annotatedFixtureMethod() {}

    @TargetScoped(pathParam = "customParam")
    static void customParamFixtureMethod() {}

    static void unannotatedFixtureMethod() {}

    @TargetScoped(pathParam = "targetId", pathParamType = TargetScoped.PathParamType.TARGET_ID)
    static void targetIdFixtureMethod() {}

    TargetScopedRequestFilter filter;

    SecurityContextResolver securityContextResolver;
    RbacRequestContext rbacRequestContext;
    RbacConfig rbacConfig;
    ResourceInfo resourceInfo;
    ContainerRequestContext requestContext;
    UriInfo uriInfo;
    MultivaluedMap<String, String> pathParameters;

    @BeforeEach
    void setUp() {
        filter = new TargetScopedRequestFilter();
        securityContextResolver = mock(SecurityContextResolver.class);
        rbacRequestContext = new RbacRequestContext();
        rbacConfig = mock(RbacConfig.class);
        resourceInfo = mock(ResourceInfo.class);
        requestContext = mock(ContainerRequestContext.class);
        uriInfo = mock(UriInfo.class);
        pathParameters = new MultivaluedHashMap<>();

        filter.securityContextResolver = securityContextResolver;
        filter.rbacRequestContext = rbacRequestContext;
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

    private Method targetIdMethod() throws NoSuchMethodException {
        return TargetScopedRequestFilterTest.class.getDeclaredMethod("targetIdFixtureMethod");
    }

    private void stubUriInfo() {
        when(requestContext.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPathParameters()).thenReturn(pathParameters);
    }

    @Test
    void noOpWhenResourceMethodIsNull() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(null);

        filter.filter(requestContext);

        assertFalse(rbacRequestContext.getResolvedNamespace().isPresent());
        verifyNoInteractions(securityContextResolver);
    }

    @Test
    void noOpWhenMethodNotAnnotated() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(unannotatedMethod());

        filter.filter(requestContext);

        assertFalse(rbacRequestContext.getResolvedNamespace().isPresent());
        verifyNoInteractions(securityContextResolver);
    }

    @Test
    void permissiveModeLeavesContextUnset() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.PERMISSIVE);

        filter.filter(requestContext);

        assertFalse(rbacRequestContext.getResolvedNamespace().isPresent());
        verifyNoInteractions(securityContextResolver);
    }

    @Test
    void basicModeLeavesContextUnset() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.BASIC);

        filter.filter(requestContext);

        assertFalse(rbacRequestContext.getResolvedNamespace().isPresent());
        verifyNoInteractions(securityContextResolver);
    }

    @Test
    void noOpWhenPathParamIsMissingOrBlank() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        stubUriInfo();
        // "jvmId" path parameter intentionally absent from pathParameters

        filter.filter(requestContext);

        assertFalse(rbacRequestContext.getResolvedNamespace().isPresent());
        verifyNoInteractions(securityContextResolver);
    }

    @Test
    void resolvesAndSetsNamespaceOnContextInOpenshiftMode() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(annotatedMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        stubUriInfo();
        pathParameters.putSingle("jvmId", "jvm-1");
        when(securityContextResolver.resolveNamespace("jvm-1")).thenReturn("team-a");

        filter.filter(requestContext);

        assertTrue(rbacRequestContext.getResolvedNamespace().isPresent());
        assertEquals("team-a", rbacRequestContext.getResolvedNamespace().get());
    }

    @Test
    void usesConfiguredPathParamName() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(customParamMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        stubUriInfo();
        pathParameters.putSingle("customParam", "jvm-custom");
        when(securityContextResolver.resolveNamespace("jvm-custom")).thenReturn("team-b");

        filter.filter(requestContext);

        assertEquals("team-b", rbacRequestContext.getResolvedNamespace().orElseThrow());
    }

    @Test
    void resolvesNamespaceByTargetIdWhenPathParamTypeIsTargetId() throws Exception {
        UUID targetId = UUID.randomUUID();
        when(resourceInfo.getResourceMethod()).thenReturn(targetIdMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        stubUriInfo();
        pathParameters.putSingle("targetId", targetId.toString());
        when(securityContextResolver.resolveNamespaceByTargetId(targetId)).thenReturn("team-c");

        filter.filter(requestContext);

        assertEquals("team-c", rbacRequestContext.getResolvedNamespace().orElseThrow());
        org.mockito.Mockito.verify(securityContextResolver).resolveNamespaceByTargetId(targetId);
        org.mockito.Mockito.verify(securityContextResolver, org.mockito.Mockito.never())
                .resolveNamespace(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void noOpWhenTargetIdPathParamIsNotAValidUuid() throws Exception {
        when(resourceInfo.getResourceMethod()).thenReturn(targetIdMethod());
        when(rbacConfig.mode()).thenReturn(RbacMode.OPENSHIFT);
        stubUriInfo();
        pathParameters.putSingle("targetId", "not-a-uuid");

        filter.filter(requestContext);

        assertFalse(rbacRequestContext.getResolvedNamespace().isPresent());
        verifyNoInteractions(securityContextResolver);
    }
}
