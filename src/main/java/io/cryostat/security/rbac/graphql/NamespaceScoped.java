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

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a GraphQL resolver method as needing a namespace-scoped permission check in addition to the
 * flat {@link RequiresPermission} check.
 *
 * <p>A pure marker — it carries no permission list of its own. The namespace-scoped check reuses
 * exactly the same permission set already declared via {@link RequiresPermission} on the method or
 * its declaring class, so the two checks can never drift apart. A method annotated
 * {@code @NamespaceScoped} must therefore also carry {@link RequiresPermission}, either directly or
 * on its declaring class; this is enforced by an ArchUnit rule.
 *
 * <p>Applied to single-resource resolver methods whose {@code @Source}-annotated parameter (the
 * parent object SmallRye GraphQL resolves before invoking this method) can be traced back to a
 * single target's Kubernetes namespace — either because the {@code @Source} parameter is itself a
 * {@code io.cryostat.targets.Target}, or because it is an entity/record exposing a {@code jvmId()}
 * accessor or a {@code target} field referencing one.
 *
 * <p>Enforcement is performed by {@link GraphQLSecurityInterceptor}, which resolves the namespace
 * centrally by inspecting the matched resolver method's arguments, rather than requiring each
 * resolver body to call the namespace-resolution infrastructure itself.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface NamespaceScoped {}
