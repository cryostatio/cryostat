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
package io.cryostat.security;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import io.cryostat.security.rbac.AccessorType;
import io.cryostat.security.rbac.AuthorizationFiltered;
import io.cryostat.security.rbac.TargetScoped;
import io.cryostat.security.rbac.graphql.NamespaceScoped;
import io.cryostat.security.rbac.graphql.RequiresPermission;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.domain.properties.CanBeAnnotated;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import io.quarkus.security.PermissionsAllowed;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import org.eclipse.microprofile.graphql.GraphQLApi;
import org.eclipse.microprofile.graphql.Mutation;
import org.eclipse.microprofile.graphql.Query;
import org.eclipse.microprofile.graphql.Source;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.junit.jupiter.api.Test;

@AnalyzeClasses(packages = "io.cryostat", importOptions = ImportOption.DoNotIncludeTests.class)
public class PermissionAnnotationArchTest {

    private static final String SCHEMA_EXTENSION = "io.cryostat.graphql.SchemaExtension";
    private static final String AUDIT_CLASS = "io.cryostat.audit.Audit";

    /**
     * Server-scoped resource classes have no target/namespace association: there is no jvmId or
     * target identifier in their request paths to resolve a Kubernetes namespace from. Their SSAR
     * checks are always performed against the installation namespace, via plain
     * {@code @PermissionsAllowed}. They must never carry {@code @AuthorizationFiltered}, which
     * assumes a per-item jvmId is available to resolve a namespace from.
     *
     * <p>{@code io.cryostat.audit.Audit} spans every tracked entity's history across all namespaces
     * at once and is therefore also server-scoped rather than per-namespace, even though two of its
     * endpoints carry a jvmId path parameter for lookup purposes — see {@link
     * #auditLogEndpointsDeclareAllReadPermissions()} and that class's {@code audit:read}
     * requirement for the admin-tier access control applied instead.
     */
    private static final Set<String> SERVER_SCOPED_RESOURCE_CLASSES =
            Set.of(
                    "io.cryostat.credentials.Credentials",
                    "io.cryostat.rules.Rules",
                    "io.cryostat.expressions.MatchExpressions",
                    "io.cryostat.events.EventTemplates",
                    "io.cryostat.jmcagent.JMCAgentTemplates",
                    "io.cryostat.security.TrustStore",
                    "io.cryostat.security.rbac.PermissionCheck",
                    "io.cryostat.Health",
                    "io.cryostat.security.Auth",
                    AUDIT_CLASS);

    /**
     * Every JAX-RS server endpoint method must
     * carry @PermissionsAllowed(inclusive=true), @TargetScoped, or @PermitAll. MicroProfile REST
     * Client interfaces (@RegisterRestClient) are excluded because they use JAX-RS annotations to
     * describe outbound calls, not inbound resources. {@code @TargetScoped} satisfies this rule on
     * its own — see {@link #targetScopedMethodsNeverAlsoCarryPermissionsAllowed()} for why it must
     * not also carry {@code @PermissionsAllowed}.
     */
    @ArchTest
    static final ArchRule REST_ENDPOINTS_HAVE_PERMISSION_ANNOTATION =
            methods()
                    .that(isHttpMethodOnConcreteNonClientClass())
                    .should(haveRestPermissionAnnotation())
                    .as(
                            "REST endpoint methods should be annotated with"
                                    + " @PermissionsAllowed(inclusive=true), @TargetScoped, or"
                                    + " @PermitAll");

    /**
     * {@code @TargetScoped} is the sole permission marker for the endpoints it is applied to:
     * {@link io.cryostat.security.rbac.TargetScopedRequestFilter} is solely responsible for
     * enforcing its declared permissions in every RBAC mode (a flat check in BASIC mode, a
     * namespace-scoped check in OPENSHIFT mode). A method carrying both {@code @TargetScoped} and
     * {@code @PermissionsAllowed} would perform the flat check twice over — once via Quarkus's own
     * interceptor, once via the filter's BASIC-mode fallback — and is a sign the migration off
     * {@code @PermissionsAllowed} for that endpoint was left incomplete.
     */
    @Test
    void targetScopedMethodsNeverAlsoCarryPermissionsAllowed() {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(new ImportOption.DoNotIncludeTests())
                        .importPackages("io.cryostat");

        Set<String> violations =
                classes.stream()
                        .flatMap(c -> c.getMethods().stream())
                        .filter(m -> m.isAnnotatedWith(TargetScoped.class))
                        .filter(m -> m.isAnnotatedWith(PermissionsAllowed.class))
                        .map(m -> m.getOwner().getFullName() + "." + m.getName())
                        .collect(Collectors.toCollection(java.util.TreeSet::new));

        assertTrue(
                violations.isEmpty(),
                String.format(
                        "Found method(s) carrying both @TargetScoped and @PermissionsAllowed: %s",
                        String.join(", ", violations)));
    }

    /**
     * Every @Query or @Mutation method in a @GraphQLApi class must carry @RequiresPermission.
     * SchemaExtension is excluded — it contains only a CDI schema-builder observer, not a resolver.
     */
    @ArchTest
    static final ArchRule GRAPHQL_QUERY_MUTATION_METHODS_HAVE_REQUIRES_PERMISSION =
            methods()
                    .that(isQueryOrMutationMethod())
                    .and()
                    .areDeclaredInClassesThat()
                    .areAnnotatedWith(GraphQLApi.class)
                    .and()
                    .areDeclaredInClassesThat()
                    .doNotHaveFullyQualifiedName(SCHEMA_EXTENSION)
                    .should()
                    .beAnnotatedWith(RequiresPermission.class)
                    .as(
                            "GraphQL @Query and @Mutation methods in @GraphQLApi classes should be"
                                    + " annotated with @RequiresPermission");

    /**
     * Every @Source resolver method in a @GraphQLApi class must carry @RequiresPermission.
     * SchemaExtension is excluded.
     */
    @ArchTest
    static final ArchRule GRAPHQL_SOURCE_METHODS_HAVE_REQUIRES_PERMISSION =
            methods()
                    .that(haveSourceAnnotatedParameterPredicate())
                    .and()
                    .areDeclaredInClassesThat()
                    .areAnnotatedWith(GraphQLApi.class)
                    .and()
                    .areDeclaredInClassesThat()
                    .doNotHaveFullyQualifiedName(SCHEMA_EXTENSION)
                    .should()
                    .beAnnotatedWith(RequiresPermission.class)
                    .as(
                            "GraphQL @Source resolver methods in @GraphQLApi classes should be"
                                    + " annotated with @RequiresPermission");

    /**
     * {@code @AuthorizationFiltered} methods that return a {@code Collection} of Panache entities
     * must use {@link AccessorType#METHOD}, not {@link AccessorType#FIELD}. Panache bytecode
     * enhancement makes entity fields private at build time, so reflective field access via {@code
     * Class.getField()} fails with {@code NoSuchFieldException}.
     */
    @ArchTest
    static final ArchRule AUTHORIZATION_FILTERED_PANACHE_ENTITIES_USE_METHOD_ACCESS =
            methods()
                    .that()
                    .areAnnotatedWith(AuthorizationFiltered.class)
                    .should(useMethodAccessForPanacheEntities())
                    .as(
                            "@AuthorizationFiltered methods returning Panache entity collections"
                                    + " should use AccessorType.METHOD");

    /**
     * {@code @AuthorizationFiltered#permissions()} entries must be well-formed {@code
     * "resource:verb"} strings. The response filter parses each entry by splitting on the first
     * {@code :}; a malformed entry (missing colon, empty resource, or empty verb) is silently
     * skipped by the filter at runtime, which fails open (the permission check is treated as
     * satisfied) rather than denying the item. This rule catches malformed entries at build time
     * instead.
     */
    @ArchTest
    static final ArchRule AUTHORIZATION_FILTERED_PERMISSIONS_ARE_WELL_FORMED =
            methods()
                    .that()
                    .areAnnotatedWith(AuthorizationFiltered.class)
                    .should(haveWellFormedAuthorizationFilteredPermissions())
                    .as(
                            "@AuthorizationFiltered methods should declare only well-formed"
                                    + " \"resource:verb\" permission strings");

    /**
     * {@code @TargetScoped#permissions()} entries must be well-formed {@code "resource:verb"}
     * strings, for the same reason as {@link #AUTHORIZATION_FILTERED_PERMISSIONS_ARE_WELL_FORMED}:
     * the request filter parses each entry by splitting on the first {@code :}, and a malformed
     * entry would be silently skipped rather than denying the request.
     */
    @ArchTest
    static final ArchRule TARGET_SCOPED_PERMISSIONS_ARE_WELL_FORMED =
            methods()
                    .that()
                    .areAnnotatedWith(TargetScoped.class)
                    .should(haveWellFormedTargetScopedPermissions())
                    .as(
                            "@TargetScoped methods should declare only well-formed"
                                    + " \"resource:verb\" permission strings");

    /**
     * {@code @NamespaceScoped} is a pure marker with no permission list of its own — it reuses
     * whatever permissions are declared via {@code @RequiresPermission} on the same method or its
     * declaring class. A {@code @NamespaceScoped} method with no {@code @RequiresPermission}
     * anywhere would have nothing to check and is always a configuration mistake.
     */
    @ArchTest
    static final ArchRule NAMESPACE_SCOPED_METHODS_HAVE_REQUIRES_PERMISSION =
            methods()
                    .that()
                    .areAnnotatedWith(NamespaceScoped.class)
                    .should(haveRequiresPermissionOnMethodOrDeclaringClass())
                    .as(
                            "@NamespaceScoped methods should also carry @RequiresPermission, either"
                                    + " on the method itself or on its declaring class");

    /**
     * Server-scoped resource classes (credentials, automated rules, match expressions, event
     * templates, JMC agent probe templates) have no target to resolve a namespace from, so they
     * must never be annotated with {@code @AuthorizationFiltered} — that mechanism is reserved for
     * aggregate listing endpoints whose items each carry a resolvable jvmId.
     */
    @ArchTest
    static final ArchRule SERVER_SCOPED_ENDPOINTS_NEVER_USE_AUTHORIZATION_FILTERED =
            methods()
                    .that()
                    .areDeclaredInClassesThat(
                            new DescribedPredicate<JavaClass>(
                                    "are server-scoped resource classes with no target namespace"
                                            + " association") {
                                @Override
                                public boolean test(JavaClass javaClass) {
                                    return SERVER_SCOPED_RESOURCE_CLASSES.contains(
                                            javaClass.getFullName());
                                }
                            })
                    .should()
                    .notBeAnnotatedWith(AuthorizationFiltered.class)
                    .as(
                            "server-scoped resource methods (no target/namespace association)"
                                    + " should not be annotated with @AuthorizationFiltered");

    /**
     * The audit log endpoints expose history for every tracked entity type. They must
     * declare @PermissionsAllowed(inclusive=true) covering every distinct {@code resource:read}
     * permission string found anywhere in the codebase, so that access to the audit log requires
     * the same permissions as reading the underlying resources directly.
     *
     * <p>The full set of read permissions is derived at test time by scanning all
     * {@code @PermissionsAllowed} annotations in the compiled sources, ensuring this rule stays
     * accurate as new resource types are introduced.
     */
    @Test
    void auditLogEndpointsDeclareAllReadPermissions() {
        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(new ImportOption.DoNotIncludeTests())
                        .importPackages("io.cryostat");

        Set<String> allReadPermissions =
                classes.stream()
                        .filter(c -> !c.getFullName().equals(AUDIT_CLASS))
                        .flatMap(c -> c.getMethods().stream())
                        .flatMap(m -> m.getAnnotations().stream())
                        .filter(a -> a.getRawType().isEquivalentTo(PermissionsAllowed.class))
                        .flatMap(
                                a -> {
                                    Object val =
                                            a.get("value")
                                                    .orElseThrow(
                                                            () ->
                                                                    new IllegalStateException(
                                                                            "@PermissionsAllowed"
                                                                                    + " missing"
                                                                                    + " value"));
                                    return Arrays.stream((String[]) val);
                                })
                        .filter(p -> p.endsWith(":read"))
                        .collect(Collectors.toSet());

        assertFalse(
                allReadPermissions.isEmpty(),
                "Expected to find at least one :read permission in the codebase");

        var auditClass = classes.get(AUDIT_CLASS);
        var auditEndpointNames = Set.of("getRevisions", "exportRevisions", "getRevisionDetail");

        for (var method : auditClass.getMethods()) {
            if (!auditEndpointNames.contains(method.getName())) {
                continue;
            }
            Set<String> declared =
                    method.getAnnotations().stream()
                            .filter(a -> a.getRawType().isEquivalentTo(PermissionsAllowed.class))
                            .flatMap(
                                    a -> {
                                        Object val =
                                                a.get("value")
                                                        .orElseThrow(
                                                                () ->
                                                                        new IllegalStateException(
                                                                                "missing value"));
                                        return Arrays.stream((String[]) val);
                                    })
                            .collect(Collectors.toSet());

            Set<String> missing =
                    allReadPermissions.stream()
                            .filter(p -> !declared.contains(p))
                            .collect(Collectors.toSet());
            assertTrue(
                    missing.isEmpty(),
                    String.format(
                            "Audit endpoint %s is missing :read permissions: %s",
                            method.getFullName(),
                            missing.stream().sorted().collect(Collectors.joining(", "))));
        }
    }

    private static DescribedPredicate<JavaMethod> isHttpMethodOnConcreteNonClientClass() {
        return new DescribedPredicate<>(
                "declared in a concrete non-REST-client class and annotated with an HTTP method") {
            @Override
            public boolean test(JavaMethod method) {
                var owner = method.getOwner();
                if (owner.isInterface()) {
                    return false;
                }
                if (owner.isAnnotatedWith(RegisterRestClient.class)) {
                    return false;
                }
                return method.isAnnotatedWith(GET.class)
                        || method.isAnnotatedWith(POST.class)
                        || method.isAnnotatedWith(PUT.class)
                        || method.isAnnotatedWith(DELETE.class)
                        || method.isAnnotatedWith(PATCH.class);
            }
        };
    }

    private static ArchCondition<JavaMethod> haveRestPermissionAnnotation() {
        return new ArchCondition<>(
                "be annotated with @PermissionsAllowed(inclusive=true), @TargetScoped, or"
                        + " @PermitAll") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                if (method.isAnnotatedWith(PermitAll.class)) {
                    return;
                }
                if (method.isAnnotatedWith(TargetScoped.class)) {
                    return;
                }
                if (method.isAnnotatedWith(PermissionsAllowed.class)) {
                    PermissionsAllowed annotation =
                            method.getAnnotationOfType(PermissionsAllowed.class);
                    if (annotation.inclusive()) {
                        return;
                    }
                    events.add(
                            SimpleConditionEvent.violated(
                                    method,
                                    String.format(
                                            "Method %s is annotated with @PermissionsAllowed but"
                                                    + " inclusive=true is not set",
                                            method.getFullName())));
                    return;
                }
                events.add(
                        SimpleConditionEvent.violated(
                                method,
                                String.format(
                                        "Method %s is missing @PermissionsAllowed(inclusive=true),"
                                                + " @TargetScoped, or @PermitAll",
                                        method.getFullName())));
            }
        };
    }

    private static ArchCondition<JavaMethod> useMethodAccessForPanacheEntities() {
        return new ArchCondition<>(
                "use AccessorType.METHOD when collection element type is a Panache entity") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                AuthorizationFiltered annotation =
                        method.getAnnotationOfType(AuthorizationFiltered.class);
                if (annotation.jvmIdAccessorType() == AccessorType.METHOD) {
                    return;
                }
                JavaType returnType = method.getReturnType();
                if (!(returnType instanceof JavaParameterizedType parameterized)) {
                    return;
                }
                JavaClass rawType = parameterized.toErasure();
                if (!rawType.isAssignableTo(Collection.class)) {
                    return;
                }
                List<JavaType> typeArgs = parameterized.getActualTypeArguments();
                if (typeArgs.isEmpty()) {
                    return;
                }
                JavaClass elementClass = typeArgs.get(0).toErasure();
                if (elementClass.isAssignableTo(PanacheEntityBase.class)) {
                    events.add(
                            SimpleConditionEvent.violated(
                                    method,
                                    String.format(
                                            "Method %s returns Collection<%s> (a Panache entity)"
                                                    + " with @AuthorizationFiltered using"
                                                    + " AccessorType.FIELD; Panache makes entity"
                                                    + " fields private at build time, use"
                                                    + " AccessorType.METHOD instead",
                                            method.getFullName(), elementClass.getSimpleName())));
                }
            }
        };
    }

    private static ArchCondition<JavaMethod> haveWellFormedTargetScopedPermissions() {
        return new ArchCondition<>("declare only well-formed \"resource:verb\" permissions") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                TargetScoped annotation = method.getAnnotationOfType(TargetScoped.class);
                for (String permission : annotation.permissions()) {
                    int colon = permission == null ? -1 : permission.indexOf(':');
                    String resource = colon < 0 ? "" : permission.substring(0, colon);
                    String verb = colon < 0 ? "" : permission.substring(colon + 1);
                    if (colon < 0 || resource.isEmpty() || verb.isEmpty()) {
                        events.add(
                                SimpleConditionEvent.violated(
                                        method,
                                        String.format(
                                                "Method %s declares malformed @TargetScoped"
                                                        + " permission '%s'; expected"
                                                        + " \"resource:verb\" with non-empty"
                                                        + " resource and verb",
                                                method.getFullName(), permission)));
                    }
                }
            }
        };
    }

    private static ArchCondition<JavaMethod> haveRequiresPermissionOnMethodOrDeclaringClass() {
        return new ArchCondition<>("have @RequiresPermission on the method or declaring class") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                boolean hasRequiresPermission =
                        method.isAnnotatedWith(RequiresPermission.class)
                                || method.getOwner().isAnnotatedWith(RequiresPermission.class);
                if (!hasRequiresPermission) {
                    events.add(
                            SimpleConditionEvent.violated(
                                    method,
                                    String.format(
                                            "Method %s is annotated @NamespaceScoped but neither it"
                                                    + " nor its declaring class carries"
                                                    + " @RequiresPermission",
                                            method.getFullName())));
                }
            }
        };
    }

    private static ArchCondition<JavaMethod> haveWellFormedAuthorizationFilteredPermissions() {
        return new ArchCondition<>("declare only well-formed \"resource:verb\" permissions") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                AuthorizationFiltered annotation =
                        method.getAnnotationOfType(AuthorizationFiltered.class);
                for (String permission : annotation.permissions()) {
                    int colon = permission == null ? -1 : permission.indexOf(':');
                    String resource = colon < 0 ? "" : permission.substring(0, colon);
                    String verb = colon < 0 ? "" : permission.substring(colon + 1);
                    if (colon < 0 || resource.isEmpty() || verb.isEmpty()) {
                        events.add(
                                SimpleConditionEvent.violated(
                                        method,
                                        String.format(
                                                "Method %s declares malformed"
                                                        + " @AuthorizationFiltered permission '%s';"
                                                        + " expected \"resource:verb\" with"
                                                        + " non-empty resource and verb",
                                                method.getFullName(), permission)));
                    }
                }
            }
        };
    }

    private static DescribedPredicate<JavaMethod> isQueryOrMutationMethod() {
        return DescribedPredicate.<JavaMethod>describe(
                        "annotated with @Query or @Mutation",
                        m ->
                                CanBeAnnotated.Predicates.annotatedWith(Query.class).test(m)
                                        || CanBeAnnotated.Predicates.annotatedWith(Mutation.class)
                                                .test(m))
                .as("annotated with @Query or @Mutation");
    }

    private static DescribedPredicate<JavaMethod> haveSourceAnnotatedParameterPredicate() {
        return new DescribedPredicate<>("have a @Source-annotated parameter") {
            @Override
            public boolean test(JavaMethod method) {
                return method.getParameterAnnotations().stream()
                        .anyMatch(
                                paramAnnotations ->
                                        paramAnnotations.stream()
                                                .anyMatch(
                                                        a ->
                                                                a.getRawType()
                                                                        .isEquivalentTo(
                                                                                Source.class)));
            }
        };
    }
}
