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

import java.lang.reflect.Method;
import java.util.UUID;

import io.vertx.ext.web.RoutingContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.apache.commons.lang3.StringUtils;
import org.jboss.logging.Logger;

/**
 * JAX-RS {@link ContainerRequestFilter} that guards single-resource endpoints annotated with {@link
 * TargetScoped}.
 *
 * <p>{@code @TargetScoped} is the sole permission marker for the endpoints it is applied to — those
 * endpoints do not also carry {@code @PermissionsAllowed}, so this filter is solely responsible for
 * enforcement in every RBAC mode (except {@link RbacMode#PERMISSIVE}, which is always a no-op):
 *
 * <ul>
 *   <li>In {@link RbacMode#BASIC} mode, each declared permission is checked as a flat,
 *       installation-namespace-scoped check via {@link UserAuthorizer#assertAuthorized(String,
 *       String)} — equivalent to what {@code @PermissionsAllowed(inclusive = true)} used to provide
 *       for these endpoints, since {@code inclusive = true} requires every listed permission to be
 *       granted.
 *   <li>In {@link RbacMode#OPENSHIFT} mode, the jvmId (or target database ID) is extracted from the
 *       path parameter named by the annotation, the Kubernetes namespace is resolved via {@link
 *       SecurityContextResolver}, and each declared permission is checked in that namespace via
 *       {@link UserAuthorizer#isAuthorized(String, String, String, String)}.
 * </ul>
 *
 * <p>Either mode aborts the request with {@code 403 Forbidden} if any check fails; otherwise the
 * request proceeds to the handler unmodified.
 *
 * <p>This runs as a standard post-match filter (no {@code @PreMatching}), so {@link
 * ResourceInfo#getResourceMethod()} and bound path parameters are already available.
 */
@Provider
public class TargetScopedRequestFilter implements ContainerRequestFilter {

    @Context ResourceInfo resourceInfo;

    @Inject UserAuthorizer userAuthorizer;
    @Inject SecurityContextResolver securityContextResolver;
    @Inject RoutingContext routingContext;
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
        logger.debugf(
                "TargetScopedRequestFilter: @TargetScoped found on %s.%s (permissions=%s,"
                        + " pathParam=%s)",
                method.getDeclaringClass().getSimpleName(),
                method.getName(),
                String.join(",", annotation.permissions()),
                annotation.pathParam());
        if (rbacConfig.mode() == RbacMode.PERMISSIVE) {
            logger.debug("TargetScopedRequestFilter: RBAC mode is PERMISSIVE, skipping check");
            return;
        }
        if (rbacConfig.mode() == RbacMode.BASIC) {
            enforceFlat(requestContext, method, annotation);
            return;
        }
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        if (StringUtils.isBlank(rawToken)) {
            logger.debugf(
                    "TargetScopedRequestFilter: raw access token is blank on RoutingContext"
                            + " attribute '%s', skipping — request will NOT be checked",
                    SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
            return;
        }
        String pathParamValue =
                requestContext.getUriInfo().getPathParameters().getFirst(annotation.pathParam());
        if (StringUtils.isBlank(pathParamValue)) {
            logger.warnf(
                    "TargetScopedRequestFilter: path parameter '%s' is missing or blank on %s.%s,"
                            + " skipping check",
                    annotation.pathParam(),
                    method.getDeclaringClass().getSimpleName(),
                    method.getName());
            return;
        }
        String namespace = resolveNamespace(annotation, pathParamValue);
        if (namespace == null) {
            logger.warnf(
                    "TargetScopedRequestFilter: path parameter '%s' value '%s' is not a valid"
                            + " target ID on %s.%s, skipping check",
                    annotation.pathParam(),
                    pathParamValue,
                    method.getDeclaringClass().getSimpleName(),
                    method.getName());
            return;
        }
        for (String permission : annotation.permissions()) {
            int colon = permission.indexOf(':');
            if (colon < 0) {
                logger.warnf(
                        "TargetScopedRequestFilter: malformed permission '%s', skipping",
                        permission);
                continue;
            }
            String resource = permission.substring(0, colon);
            String verb = permission.substring(colon + 1);
            if (!userAuthorizer.isAuthorized(resource, verb, namespace, rawToken)) {
                logger.debugf(
                        "TargetScopedRequestFilter: DENIED %s:%s in namespace '%s' for '%s'",
                        resource, verb, namespace, pathParamValue);
                requestContext.abortWith(Response.status(Response.Status.FORBIDDEN).build());
                return;
            }
        }
        logger.debugf(
                "TargetScopedRequestFilter: ALLOWED '%s' in namespace '%s'",
                pathParamValue, namespace);
    }

    /**
     * In {@link RbacMode#BASIC} mode there is no per-namespace concept to check against, so each
     * declared permission is checked as a flat, installation-namespace-scoped check instead — the
     * same check {@code @PermissionsAllowed(inclusive = true)} would have performed.
     */
    private void enforceFlat(
            ContainerRequestContext requestContext, Method method, TargetScoped annotation) {
        for (String permission : annotation.permissions()) {
            int colon = permission.indexOf(':');
            if (colon < 0) {
                logger.warnf(
                        "TargetScopedRequestFilter: malformed permission '%s', skipping",
                        permission);
                continue;
            }
            String resource = permission.substring(0, colon);
            String verb = permission.substring(colon + 1);
            try {
                userAuthorizer.assertAuthorized(resource, verb);
            } catch (ForbiddenException e) {
                logger.debugf(
                        "TargetScopedRequestFilter: DENIED flat check %s:%s for %s.%s",
                        resource,
                        verb,
                        method.getDeclaringClass().getSimpleName(),
                        method.getName());
                requestContext.abortWith(Response.status(Response.Status.FORBIDDEN).build());
                return;
            }
        }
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
