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

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a JAX-RS resource method as addressing a single live target identified by a jvmId (or, with
 * {@link #pathParamType()} set to {@link PathParamType#TARGET_ID}, a stable target database ID)
 * path parameter. The {@link TargetScopedRequestFilter} intercepts the request before the handler
 * runs and checks each declared permission, aborting the request with {@code 403 Forbidden} if any
 * check fails.
 *
 * <p>Applied to single-resource endpoints (not aggregate listings — see {@link
 * AuthorizationFiltered} for those) that carry a path parameter resolvable to a single target's
 * namespace.
 *
 * <p>{@code @TargetScoped} is this annotation's sole permission marker: these endpoints must not
 * also carry {@code @PermissionsAllowed}, which would otherwise perform a redundant,
 * non-namespace-aware check against the same permission strings (enforced by an ArchUnit rule). In
 * {@link RbacMode#OPENSHIFT} mode the filter resolves the referenced target's namespace and checks
 * each permission there; in {@link RbacMode#BASIC} mode, where there is no per-namespace concept,
 * it instead performs the equivalent flat, installation-namespace-scoped check itself. In {@link
 * RbacMode#PERMISSIVE} mode the filter is a no-op and the request proceeds to the handler
 * unmodified.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface TargetScoped {

    /**
     * The {@code resource:verb} permission strings to check in the request's resolved namespace.
     * All permissions must be granted for the request to proceed.
     */
    String[] permissions();

    /**
     * Name of the path parameter carrying the identifier used to resolve the target's namespace.
     * Its kind (jvmId vs. target database ID) is given by {@link #pathParamType()}.
     */
    String pathParam() default "jvmId";

    /**
     * Whether {@link #pathParam()} holds a jvmId (the default) or a target's stable database ID.
     * Target ID resolution is needed for endpoints that must operate on a target before it has
     * established a live connection and therefore before it has a jvmId fingerprint — for example,
     * testing a candidate credential against a target that requires that credential to connect.
     */
    PathParamType pathParamType() default PathParamType.JVM_ID;

    /** The kind of identifier a {@link TargetScoped} path parameter holds. */
    enum PathParamType {
        /** The path parameter is a jvmId, resolved via {@code Target.getTargetByJvmId}. */
        JVM_ID,
        /**
         * The path parameter is a target's database ID (UUID), resolved via {@code
         * Target.getTargetById}.
         */
        TARGET_ID
    }
}
