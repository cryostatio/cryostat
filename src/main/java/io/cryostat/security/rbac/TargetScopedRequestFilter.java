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

import java.util.Optional;
import java.util.UUID;

import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import org.apache.commons.lang3.StringUtils;
import org.jboss.logging.Logger;

/**
 * JAX-RS {@link ContainerRequestFilter} that supplies namespace context for single-resource
 * endpoints annotated with {@link TargetScoped}.
 *
 * <p>This filter performs no permission check and never aborts the request. It only resolves the
 * Kubernetes namespace for the path parameter named by {@link TargetScoped}, and stores the result
 * on the request-scoped {@link RbacRequestContext} for {@link SsarAuthorizer}'s permission checker
 * to consume when the method's {@code @PermissionsAllowed} annotation is later evaluated.
 *
 * <p>In {@link RbacMode#PERMISSIVE} and {@link RbacMode#BASIC} modes the filter is a no-op: there
 * is no per-namespace concept to resolve against (BASIC mode's identity carries only flat
 * permissions), so {@link RbacRequestContext} is left unset and the permission check falls back to
 * the installation namespace, same as any other endpoint. If the path parameter is missing/blank,
 * or (for {@link TargetScoped.PathParamType#TARGET_ID}) is not a valid UUID, the context is
 * likewise left unset rather than the request being aborted — the subsequent
 * {@code @PermissionsAllowed} check still runs, just scoped to the installation namespace.
 *
 * <p>This runs as a standard post-match filter (no {@code @PreMatching}), so {@link
 * ResourceInfo#getResourceMethod()} and bound path parameters are already available, and it runs
 * before any CDI interceptor (including {@code @PermissionsAllowed}'s) bound to the resource method
 * fires.
 */
@Provider
public class TargetScopedRequestFilter implements ContainerRequestFilter {

    @Context ResourceInfo resourceInfo;

    @Inject SecurityContextResolver securityContextResolver;
    @Inject RbacRequestContext rbacRequestContext;
    @Inject RbacConfig rbacConfig;
    @Inject Logger logger;

    @Override
    public void filter(ContainerRequestContext requestContext) {
        var method = resourceInfo.getResourceMethod();
        if (method == null) {
            logger.debug(
                    "TargetScopedRequestFilter: resourceInfo.getResourceMethod() is null,"
                            + " skipping");
            return;
        }
        TargetScoped annotation = method.getAnnotation(TargetScoped.class);
        if (annotation == null) {
            logger.debugf(
                    "TargetScopedRequestFilter: no @TargetScoped on %s.%s, skipping",
                    method.getDeclaringClass().getSimpleName(), method.getName());
            return;
        }
        if (rbacConfig.mode() != RbacMode.OPENSHIFT) {
            logger.debugf(
                    "TargetScopedRequestFilter: RBAC mode is %s, leaving namespace context unset",
                    rbacConfig.mode());
            return;
        }
        String pathParamValue =
                requestContext.getUriInfo().getPathParameters().getFirst(annotation.pathParam());
        if (StringUtils.isBlank(pathParamValue)) {
            logger.warnf(
                    "TargetScopedRequestFilter: path parameter '%s' is missing or blank on %s.%s,"
                            + " leaving namespace context unset",
                    annotation.pathParam(),
                    method.getDeclaringClass().getSimpleName(),
                    method.getName());
            return;
        }
        String namespace = resolveNamespace(annotation, pathParamValue);
        if (namespace == null) {
            logger.warnf(
                    "TargetScopedRequestFilter: path parameter '%s' value '%s' is not a valid"
                            + " target ID on %s.%s, leaving namespace context unset",
                    annotation.pathParam(),
                    pathParamValue,
                    method.getDeclaringClass().getSimpleName(),
                    method.getName());
            return;
        }
        logger.debugf(
                "TargetScopedRequestFilter: resolved namespace '%s' for '%s' on %s.%s",
                namespace,
                pathParamValue,
                method.getDeclaringClass().getSimpleName(),
                method.getName());
        rbacRequestContext.setResolvedNamespace(Optional.of(namespace));
    }

    private String resolveNamespace(TargetScoped annotation, String pathParamValue) {
        if (annotation.pathParamType() == TargetScoped.PathParamType.TARGET_ID) {
            UUID targetId;
            try {
                targetId = UUID.fromString(pathParamValue);
            } catch (IllegalArgumentException e) {
                return null;
            }
            return securityContextResolver.resolveNamespaceByTargetId(targetId);
        }
        return securityContextResolver.resolveNamespace(pathParamValue);
    }
}
