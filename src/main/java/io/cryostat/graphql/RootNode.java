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
package io.cryostat.graphql;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import io.cryostat.discovery.DiscoveryNode;
import io.cryostat.graphql.matchers.LabelSelectorMatcher;
import io.cryostat.security.rbac.RbacConfig;
import io.cryostat.security.rbac.RbacMode;
import io.cryostat.security.rbac.SecurityContextResolver;
import io.cryostat.security.rbac.SsarAuthorizer;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.security.rbac.graphql.RequiresPermission;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.smallrye.graphql.api.Nullable;
import io.vertx.ext.web.RoutingContext;
import jakarta.inject.Inject;
import org.eclipse.microprofile.graphql.Description;
import org.eclipse.microprofile.graphql.GraphQLApi;
import org.eclipse.microprofile.graphql.Query;
import org.eclipse.microprofile.graphql.Source;
import org.hibernate.Hibernate;

@GraphQLApi
public class RootNode {

    @Inject UserAuthorizer userAuthorizer;
    @Inject SecurityContextResolver securityContextResolver;
    @Inject RbacConfig rbacConfig;
    @Inject RoutingContext routingContext;

    @Query("rootNode")
    @RequiresPermission("discoverynodes:read")
    @Description("Get the root target discovery node")
    public DiscoveryNode getRootNode() {
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        return filterAuthorizedTargets(
                DiscoveryNode.getUniverse(),
                userAuthorizer,
                securityContextResolver,
                rbacConfig,
                rawToken);
    }

    @RequiresPermission("discoverynodes:read")
    @Description(
            "Get target nodes that are descendants of this node. That is, get the set of leaf nodes"
                    + " from anywhere below this node's subtree.")
    public List<DiscoveryNode> descendantTargets(
            @Source DiscoveryNode discoveryNode, DiscoveryNodeFilter filter) {
        // TODO do this filtering at the database query level as much as possible. As is, this will
        // load the entire discovery tree out of the database, then perform the filtering at the
        // application level.
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        return QuarkusTransaction.requiringNew()
                .call(
                        () -> {
                            DiscoveryNode node = DiscoveryNode.findById(discoveryNode.id);
                            if (node == null) {
                                node = discoveryNode;
                            }
                            Set<DiscoveryNode> descendants =
                                    recurseChildren(node, n -> n.target != null);
                            // Initialize target field while transaction is active to prevent
                            // LazyInitializationException when GraphQL field resolvers access it
                            descendants.forEach(
                                    n -> {
                                        if (n.target != null) {
                                            Hibernate.initialize(n.target);
                                        }
                                    });
                            return descendants.stream()
                                    .filter(n -> filter == null ? true : filter.test(n))
                                    .filter(
                                            n ->
                                                    rbacConfig.mode() != RbacMode.OPENSHIFT
                                                            || userAuthorizer.isAuthorized(
                                                                    "targets",
                                                                    "read",
                                                                    securityContextResolver
                                                                            .resolveNamespace(
                                                                                    n.target.jvmId),
                                                                    rawToken))
                                    .toList();
                        });
    }

    /**
     * Returns a copy of {@code node} with any subtree rooted at a target the caller is not
     * authorized to view (per {@code targets:read} in that target's resolved namespace) pruned out.
     * A no-op outside {@link RbacMode#OPENSHIFT}, returning {@code node} unchanged.
     *
     * <p>This is a GraphQL-tree-shaped analogue of the REST {@code Discovery.filterNodeDfs}
     * mechanism, simplified to gate on any node carrying a non-null {@code target} rather than
     * distinguishing Kubernetes-specific node types, since this tree is walked generically here
     * rather than through the Kubernetes discovery realm structure.
     */
    static DiscoveryNode filterAuthorizedTargets(
            DiscoveryNode node,
            UserAuthorizer userAuthorizer,
            SecurityContextResolver securityContextResolver,
            RbacConfig rbacConfig,
            String rawToken) {
        if (rbacConfig.mode() != RbacMode.OPENSHIFT) {
            return node;
        }
        return filterAuthorizedTargetsDfs(node, userAuthorizer, securityContextResolver, rawToken);
    }

    private static DiscoveryNode filterAuthorizedTargetsDfs(
            DiscoveryNode node,
            UserAuthorizer userAuthorizer,
            SecurityContextResolver securityContextResolver,
            String rawToken) {
        DiscoveryNode copy = copyNode(node);
        if (node.children == null) {
            return copy;
        }
        for (DiscoveryNode child : node.children) {
            if (child.target != null) {
                String namespace = securityContextResolver.resolveNamespace(child.target.jvmId);
                if (!userAuthorizer.isAuthorized("targets", "read", namespace, rawToken)) {
                    continue;
                }
            }
            copy.children.add(
                    filterAuthorizedTargetsDfs(
                            child, userAuthorizer, securityContextResolver, rawToken));
        }
        return copy;
    }

    private static DiscoveryNode copyNode(DiscoveryNode node) {
        DiscoveryNode copy = new DiscoveryNode();
        copy.id = node.id;
        copy.name = node.name;
        copy.nodeType = node.nodeType;
        copy.labels = node.labels;
        copy.target = node.target;
        copy.children = new ArrayList<>();
        return copy;
    }

    static Set<DiscoveryNode> recurseChildren(DiscoveryNode node, Predicate<DiscoveryNode> p) {
        Predicate<DiscoveryNode> predicate;
        if (p == null) {
            predicate = n -> true;
        } else {
            predicate = p;
        }
        Set<DiscoveryNode> result = new HashSet<>();
        if (predicate.test(node)) {
            result.add(node);
        }
        if (node.children != null) {
            node.children.forEach(c -> result.addAll(recurseChildren(c, predicate)));
        }
        return result;
    }

    public static class DiscoveryNodeFilter implements Predicate<DiscoveryNode> {
        public @Nullable String id;
        public @Nullable List<String> ids;
        public @Nullable String targetId;
        public @Nullable List<String> targetIds;
        public @Nullable String jvmId;
        public @Nullable List<String> jvmIds;
        public @Nullable String name;
        public @Nullable List<String> names;
        public @Nullable String alias;
        public @Nullable List<String> aliases;
        public @Nullable List<String> nodeTypes;
        public @Nullable List<String> labels;
        public @Nullable List<String> annotations;

        @Override
        public boolean test(DiscoveryNode t) {
            Predicate<DiscoveryNode> matchesId =
                    n -> id == null || (n.id != null && id.equals(n.id.toString()));
            Predicate<DiscoveryNode> matchesIds =
                    n -> ids == null || (n.id != null && ids.contains(n.id.toString()));
            Predicate<DiscoveryNode> matchesJvmId =
                    n -> jvmId == null || (n.target != null && jvmId.equals(n.target.jvmId));
            Predicate<DiscoveryNode> matchesJvmIds =
                    n -> jvmIds == null || (n.target != null && jvmIds.contains(n.target.jvmId));
            Predicate<DiscoveryNode> matchesTargetId =
                    n ->
                            targetId == null
                                    || (n.target != null
                                            && n.target.id != null
                                            && targetId.equals(n.target.id.toString()));
            Predicate<DiscoveryNode> matchesTargetIds =
                    n ->
                            targetIds == null
                                    || (n.target != null
                                            && n.target.id != null
                                            && targetIds.contains(n.target.id.toString()));
            Predicate<DiscoveryNode> matchesName = n -> name == null || name.equals(n.name);
            Predicate<DiscoveryNode> matchesNames = n -> names == null || names.contains(n.name);
            Predicate<DiscoveryNode> matchesAlias =
                    n -> alias == null || (n.target != null && alias.equals(n.target.alias));
            Predicate<DiscoveryNode> matchesAliases =
                    n -> aliases == null || (n.target != null && aliases.contains(n.target.alias));
            Predicate<DiscoveryNode> matchesNodeTypes =
                    n -> nodeTypes == null || nodeTypes.contains(n.nodeType);
            Predicate<DiscoveryNode> matchesLabels =
                    n ->
                            labels == null
                                    || labels.stream()
                                            .allMatch(
                                                    label ->
                                                            LabelSelectorMatcher.parse(label)
                                                                    .test(n.labels));
            Predicate<DiscoveryNode> matchesAnnotations =
                    n -> {
                        if (annotations == null) return true;
                        if (n.target == null || n.target.annotations == null) return false;
                        var merged = n.target.annotations.merged();
                        return annotations.stream()
                                .allMatch(
                                        annotation ->
                                                LabelSelectorMatcher.parse(annotation)
                                                        .test(merged));
                    };

            return List.of(
                            matchesId,
                            matchesIds,
                            matchesJvmId,
                            matchesJvmIds,
                            matchesTargetId,
                            matchesTargetIds,
                            matchesName,
                            matchesNames,
                            matchesAlias,
                            matchesAliases,
                            matchesNodeTypes,
                            matchesLabels,
                            matchesAnnotations)
                    .stream()
                    .reduce(x -> true, Predicate::and)
                    .test(t);
        }
    }
}
