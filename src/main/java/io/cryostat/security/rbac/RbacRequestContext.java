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

import jakarta.enterprise.context.RequestScoped;

/**
 * Holds the per-request resolved Kubernetes namespace, set by {@link TargetScopedRequestFilter}
 * after it reads a {@link TargetScoped}-annotated method's path parameter, and consumed by {@link
 * SsarAuthorizer}'s permission checker when it later performs a {@code SelfSubjectAccessReview} for
 * a {@code @PermissionsAllowed}-declared permission.
 *
 * <p>When no {@link TargetScoped} filter has run for the current request (or it could not resolve a
 * namespace), {@link #getResolvedNamespace()} returns {@link Optional#empty()}, and callers should
 * fall back to the installation namespace.
 */
@RequestScoped
public class RbacRequestContext {

    private Optional<String> resolvedNamespace = Optional.empty();

    public Optional<String> getResolvedNamespace() {
        return resolvedNamespace;
    }

    public void setResolvedNamespace(Optional<String> resolvedNamespace) {
        this.resolvedNamespace = resolvedNamespace == null ? Optional.empty() : resolvedNamespace;
    }
}
