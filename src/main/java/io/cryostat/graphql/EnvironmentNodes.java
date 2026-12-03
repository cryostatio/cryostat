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

import java.util.List;

import io.cryostat.discovery.DiscoveryNode;
import io.cryostat.graphql.RootNode.DiscoveryNodeFilter;
import io.cryostat.security.rbac.RbacConfig;
import io.cryostat.security.rbac.SecurityContextResolver;
import io.cryostat.security.rbac.SsarAuthorizer;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.security.rbac.graphql.RequiresPermission;

import io.smallrye.graphql.api.Nullable;
import io.vertx.ext.web.RoutingContext;
import jakarta.inject.Inject;
import org.eclipse.microprofile.graphql.Description;
import org.eclipse.microprofile.graphql.GraphQLApi;
import org.eclipse.microprofile.graphql.Query;

@GraphQLApi
public class EnvironmentNodes {

    @Inject UserAuthorizer userAuthorizer;
    @Inject SecurityContextResolver securityContextResolver;
    @Inject RbacConfig rbacConfig;
    @Inject RoutingContext routingContext;

    @Query("environmentNodes")
    @RequiresPermission("discoverynodes:read")
    @Description("Get all environment nodes in the discovery tree with optional filtering")
    public List<DiscoveryNode> environmentNodes(@Nullable DiscoveryNodeFilter filter) {
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        return RootNode.recurseChildren(DiscoveryNode.getUniverse(), node -> node.target == null)
                .stream()
                .filter(n -> filter == null ? true : filter.test(n))
                .map(
                        n ->
                                RootNode.filterAuthorizedTargets(
                                        n,
                                        userAuthorizer,
                                        securityContextResolver,
                                        rbacConfig,
                                        rawToken))
                .toList();
    }
}
