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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;

import io.cryostat.security.rbac.PermissionMapper;
import io.cryostat.security.rbac.RbacConfig;
import io.cryostat.security.rbac.RbacMode;
import io.cryostat.security.rbac.SecurityContextResolver;
import io.cryostat.security.rbac.SsarAuthorizer;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.targets.Target;

import io.quarkus.security.identity.SecurityIdentity;
import io.smallrye.graphql.execution.event.InvokeInfo;
import io.smallrye.mutiny.TimeoutException;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.eclipse.microprofile.graphql.Source;
import org.jboss.logging.Logger;

/**
 * Enforces {@link RequiresPermission} and {@link NamespaceScoped} annotations on GraphQL resolver
 * methods before invocation.
 *
 * <p>SmallRye GraphQL fires an {@link InvokeInfo} CDI event just before each resolver method is
 * called, provided {@code quarkus.smallrye-graphql.events.enabled} is true. The event carries the
 * {@link Method} object and the resolved invocation arguments (including the resolved
 * {@code @Source} parent object for nested field resolvers).
 *
 * <p>Exactly one of two checks is performed per invocation, never both:
 *
 * <ul>
 *   <li>If the method has no {@link NamespaceScoped} annotation (or mode is not {@code OPENSHIFT}),
 *       each permission collected from {@link RequiresPermission} (method or declaring class) is
 *       checked as a flat permission against the current {@link SecurityIdentity}. This check is
 *       scoped to the installation namespace in {@code OPENSHIFT} mode (or is a no-op outside it,
 *       aside from {@code BASIC} mode's identity-level role check).
 *   <li>If the method carries {@link NamespaceScoped} and mode is {@code OPENSHIFT}, the flat check
 *       above is skipped entirely, and instead the resolved invocation arguments are inspected for
 *       a {@code @Source}-annotated parameter from which a jvmId can be extracted (directly, via a
 *       {@code jvmId()} accessor, or via a {@code target} field); the namespace for that jvmId is
 *       resolved via {@link SecurityContextResolver}, and each permission collected from {@link
 *       RequiresPermission} ({@link NamespaceScoped} is a pure marker with no permission list of
 *       its own, so the two can never diverge) is checked in that namespace via {@link
 *       UserAuthorizer#isAuthorized(String, String, String, String)} instead of the installation
 *       namespace. When no {@code @Source} argument is found, this falls back to the installation
 *       namespace (fail closed, not fail open). When no {@link RequiresPermission} permissions were
 *       collected at all (a misconfigured resolver — an ArchUnit rule should prevent this), this
 *       fails closed with a denial rather than silently skipping.
 * </ul>
 *
 * <p>A failing check aborts the operation with a GraphQL error.
 *
 * <p>Each flat permission check waits at most {@link #CHECK_TIMEOUT}; a check that does not
 * complete in that time is treated as a denial.
 *
 * <p>In {@code PERMISSIVE} mode all operations proceed without any check. Outside {@code OPENSHIFT}
 * mode, a {@link NamespaceScoped} method falls back to the flat installation-namespace check
 * instead of the namespace-scoped one, since there is no per-namespace concept to check against in
 * {@code BASIC} mode.
 */
@ApplicationScoped
public class GraphQLSecurityInterceptor {

    @Inject RbacConfig rbacConfig;
    @Inject SecurityIdentity securityIdentity;
    @Inject SecurityContextResolver securityContextResolver;
    @Inject UserAuthorizer userAuthorizer;
    @Inject RoutingContext routingContext;
    @Inject Logger logger;

    void beforeInvoke(@Observes InvokeInfo invokeInfo) throws GraphQLException {
        if (rbacConfig.mode() == RbacMode.PERMISSIVE) {
            return;
        }

        Method method = invokeInfo.getOperationMethod();
        List<String> required = collectRequiredPermissions(method);
        NamespaceScoped namespaceScoped = method.getAnnotation(NamespaceScoped.class);

        if (namespaceScoped != null && rbacConfig.mode() == RbacMode.OPENSHIFT) {
            enforceNamespaceScoped(invokeInfo, method, required);
            return;
        }

        if (!required.isEmpty()) {
            for (String permissionName : required) {
                if (!checkFlatPermission(permissionName)) {
                    logger.debugf(
                            "GraphQL permission check failed: %s for method %s",
                            permissionName, method.getName());
                    throw forbidden();
                }
            }
        }
    }

    private void enforceNamespaceScoped(
            InvokeInfo invokeInfo, Method method, List<String> permissions)
            throws GraphQLException {
        if (permissions.isEmpty()) {
            logger.warnf(
                    "GraphQLSecurityInterceptor: @NamespaceScoped on %s.%s has no"
                            + " @RequiresPermission permissions to check, denying",
                    method.getDeclaringClass().getSimpleName(), method.getName());
            throw forbidden();
        }
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        if (StringUtils.isBlank(rawToken)) {
            logger.debugf(
                    "GraphQLSecurityInterceptor: raw access token is blank on RoutingContext"
                            + " attribute '%s' for method %s, skipping namespace-scoped check"
                            + " — the flat permission check already ran",
                    SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN, method.getName());
            return;
        }
        String jvmId = findSourceJvmId(method, invokeInfo.getOperationTransformedArguments());
        String namespace =
                jvmId != null
                        ? securityContextResolver.resolveNamespace(jvmId)
                        : securityContextResolver.resolveNamespace();
        if (jvmId == null) {
            logger.debugf(
                    "GraphQLSecurityInterceptor: no namespace-resolvable @Source argument found"
                            + " on %s.%s, falling back to installation namespace",
                    method.getDeclaringClass().getSimpleName(), method.getName());
        }
        for (String permission : permissions) {
            int colon = permission.indexOf(':');
            if (colon < 0) {
                logger.warnf(
                        "GraphQLSecurityInterceptor: malformed permission '%s' on %s.%s, skipping",
                        permission, method.getDeclaringClass().getSimpleName(), method.getName());
                continue;
            }
            String resource = permission.substring(0, colon);
            String verb = permission.substring(colon + 1);
            if (!userAuthorizer.isAuthorized(resource, verb, namespace, rawToken)) {
                logger.debugf(
                        "GraphQLSecurityInterceptor: DENIED %s:%s in namespace '%s' for %s.%s",
                        resource,
                        verb,
                        namespace,
                        method.getDeclaringClass().getSimpleName(),
                        method.getName());
                throw forbidden();
            }
        }
    }

    /**
     * Finds the method's {@code @Source}-annotated parameter (if any) in the supplied invocation
     * arguments and extracts a jvmId from it.
     */
    private String findSourceJvmId(Method method, Object[] args) {
        if (args == null) {
            return null;
        }
        Parameter[] params = method.getParameters();
        for (int i = 0; i < params.length && i < args.length; i++) {
            if (params[i].isAnnotationPresent(Source.class)) {
                return extractJvmId(args[i]);
            }
        }
        return null;
    }

    /**
     * Extracts a jvmId from a {@code @Source} argument: directly if it is a {@link Target}, via a
     * {@code jvmId()} accessor (covers the archived-recording/heap-dump/thread-dump/unified-log
     * records), or via a public {@code target} field (covers {@code ActiveRecording}).
     */
    private String extractJvmId(Object source) {
        if (source == null) {
            return null;
        }
        if (source instanceof Target target) {
            return target.jvmId;
        }
        try {
            Method jvmIdAccessor = source.getClass().getMethod("jvmId");
            Object value = jvmIdAccessor.invoke(source);
            if (value != null) {
                return value.toString();
            }
        } catch (NoSuchMethodException ignored) {
            // fall through to the target-field strategy below
        } catch (ReflectiveOperationException e) {
            logger.debugf(
                    e,
                    "GraphQLSecurityInterceptor: failed to invoke jvmId() on %s",
                    source.getClass());
        }
        try {
            Field targetField = source.getClass().getField("target");
            Object targetValue = targetField.get(source);
            if (targetValue instanceof Target target) {
                return target.jvmId;
            }
        } catch (NoSuchFieldException ignored) {
            // no target-bearing strategy applies to this source type
        } catch (ReflectiveOperationException e) {
            logger.debugf(
                    e,
                    "GraphQLSecurityInterceptor: failed to read target field on %s",
                    source.getClass());
        }
        return null;
    }

    private boolean checkFlatPermission(String permissionName) {
        try {
            return securityIdentity
                    .checkPermission(PermissionMapper.toPermission(permissionName))
                    .await()
                    .atMost(UserAuthorizer.RBAC_CHECK_TIMEOUT);
        } catch (TimeoutException e) {
            logger.warnf(
                    "GraphQL permission check timed out after %s: %s, denying",
                    UserAuthorizer.RBAC_CHECK_TIMEOUT, permissionName);
            return false;
        }
    }

    private static GraphQLException forbidden() {
        return new GraphQLException(
                "Forbidden: insufficient permissions",
                GraphQLException.ExceptionType.ExecutionAborted);
    }

    private List<String> collectRequiredPermissions(Method method) {
        List<String> permissions = new ArrayList<>();
        RequiresPermission typeAnnotation =
                method.getDeclaringClass().getAnnotation(RequiresPermission.class);
        if (typeAnnotation != null) {
            permissions.addAll(List.of(typeAnnotation.value()));
        }
        RequiresPermission methodAnnotation = method.getAnnotation(RequiresPermission.class);
        if (methodAnnotation != null) {
            permissions.addAll(List.of(methodAnnotation.value()));
        }
        return permissions;
    }
}
