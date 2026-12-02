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

import io.cryostat.targets.Target;

import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Centralises the per-namespace authorization predicate used by aggregate queries/listings and
 * fan-out mutations, across both REST and GraphQL, to filter out or skip items/targets the caller
 * is not authorized to see or act on, rather than failing the whole request.
 *
 * <p>Both methods short-circuit to {@code true} outside {@link RbacMode#OPENSHIFT} mode, without
 * touching {@link SecurityContextResolver} or the raw bearer token, matching the no-op convention
 * established by {@link AuthorizationFilteredResponseFilter} and {@link TargetScopedRequestFilter}.
 */
@ApplicationScoped
public class NamespaceAuthorizationHelper {

    @Inject RbacConfig rbacConfig;
    @Inject SecurityContextResolver securityContextResolver;
    @Inject UserAuthorizer userAuthorizer;
    @Inject RoutingContext routingContext;

    /**
     * Returns whether the caller holds {@code resource:verb} in the namespace resolved for {@code
     * jvmId}.
     *
     * @param jvmId the JVM instance fingerprint to resolve a namespace for
     * @param resource the resource part of the permission, e.g. {@code archivedrecordings}
     * @param verb the verb part of the permission, e.g. {@code read}
     * @return {@code true} if the permission is granted (or mode is not OPENSHIFT)
     */
    public boolean isAuthorizedForJvmId(String jvmId, String resource, String verb) {
        if (rbacConfig.mode() != RbacMode.OPENSHIFT) {
            return true;
        }
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        String namespace = securityContextResolver.resolveNamespace(jvmId);
        return userAuthorizer.isAuthorized(resource, verb, namespace, rawToken);
    }

    /**
     * Returns whether the caller holds {@code resource:verb} in the namespace resolved for {@code
     * target}'s jvmId. Equivalent to {@code isAuthorizedForJvmId(target.jvmId, resource, verb)}.
     *
     * @param target the target whose namespace should be resolved
     * @param resource the resource part of the permission, e.g. {@code activerecordings}
     * @param verb the verb part of the permission, e.g. {@code write}
     * @return {@code true} if the permission is granted (or mode is not OPENSHIFT)
     */
    public boolean isAuthorizedForTarget(Target target, String resource, String verb) {
        return isAuthorizedForJvmId(target.jvmId, resource, verb);
    }
}
