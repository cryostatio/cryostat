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
package io.cryostat.reports;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Stack;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import io.cryostat.core.reports.InterruptibleReportGenerator.AnalysisResult;
import io.cryostat.discovery.DiscoveryNode;
import io.cryostat.discovery.NodeType.BaseNodeType;
import io.cryostat.recordings.ActiveRecordings;
import io.cryostat.recordings.ArchivedRecordings.ArchivedRecording;
import io.cryostat.recordings.LongRunningRequestGenerator;
import io.cryostat.recordings.LongRunningRequestGenerator.ActiveReportCompletion;
import io.cryostat.recordings.LongRunningRequestGenerator.ArchivedReportCompletion;
import io.cryostat.recordings.LongRunningRequestGenerator.ArchivedReportRequest;
import io.cryostat.recordings.RecordingHelper;
import io.cryostat.security.rbac.RbacConfig;
import io.cryostat.security.rbac.RbacMode;
import io.cryostat.security.rbac.SecurityContextResolver;
import io.cryostat.security.rbac.SsarAuthorizer;
import io.cryostat.security.rbac.TargetScoped;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.targets.Target;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.quarkus.cache.Cache;
import io.quarkus.cache.CacheName;
import io.quarkus.cache.CaffeineCache;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.security.PermissionsAllowed;
import io.quarkus.vertx.ConsumeEvent;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.hibernate.envers.AuditReaderFactory;
import org.hibernate.envers.query.AuditEntity;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestResponse;

@Path("/api/v5/metrics/reports")
public class AnalysisReportAggregator {

    @Inject EventBus bus;
    @Inject Logger logger;
    @Inject EntityManager em;

    public static final String AUTOANALYZE_LABEL = "autoanalyze";
    static final String AGGREGATOR_CACHE_NAME = "reports-aggregator";

    @Inject
    @CacheName(AGGREGATOR_CACHE_NAME)
    Cache cache;

    @Inject RecordingHelper recordingHelper;
    @Inject SecurityContextResolver securityContextResolver;
    @Inject UserAuthorizer userAuthorizer;
    @Inject RoutingContext routingContext;
    @Inject RbacConfig rbacConfig;

    @ConsumeEvent(value = ActiveRecordings.ARCHIVED_RECORDING_CREATED, blocking = true)
    public void onMessage(ArchivedRecording recording) {
        var autoanalyze = recording.metadata().labels().get(AUTOANALYZE_LABEL);
        if (Boolean.parseBoolean(autoanalyze)) {
            var jvmId = recording.jvmId();
            getOrCreateEntry(jvmId)
                    .subscribe()
                    .with(
                            entry -> {
                                try {
                                    if (recording.archivedTime() < entry.timestamp()) {
                                        // cached data is fresher
                                        return;
                                    }
                                    var filename = recording.name();
                                    logger.tracev(
                                            "Triggering batch report processing for {0}/{1}.",
                                            jvmId, filename);
                                    var request =
                                            new ArchivedReportRequest(
                                                    UUID.randomUUID().toString(),
                                                    Pair.of(jvmId, filename));
                                    var future = new CompletableFuture<Entry>();
                                    bus.<Map<String, AnalysisResult>>request(
                                                    LongRunningRequestGenerator
                                                            .ARCHIVE_REPORT_REQUEST_ADDRESS,
                                                    request)
                                            .subscribe()
                                            .with(
                                                    report ->
                                                            future.complete(
                                                                    new Entry(
                                                                            recording
                                                                                    .archivedTime(),
                                                                            entry.ownerChain(),
                                                                            report.body())));
                                    cache.as(CaffeineCache.class).put(jvmId, future);
                                } catch (Exception e) {
                                    logger.warnv(
                                            e,
                                            "Failed to process archived recording {0}/{1}",
                                            jvmId,
                                            recording.name());
                                }
                            });
        }
    }

    @ConsumeEvent(
            value = LongRunningRequestGenerator.ACTIVE_REPORT_COMPLETE_ADDRESS,
            blocking = true)
    public void onMessage(ActiveReportCompletion evt) {
        var jvmId = evt.recording().target.jvmId;
        getOrCreateEntry(jvmId)
                .subscribe()
                .with(
                        entry -> {
                            try {
                                long now = Instant.now().getEpochSecond();
                                if (now < entry.timestamp()) {
                                    // cached data is fresher
                                    return;
                                }
                                cache.as(CaffeineCache.class)
                                        .put(
                                                jvmId,
                                                CompletableFuture.completedFuture(
                                                        new Entry(
                                                                now,
                                                                entry.ownerChain(),
                                                                evt.report())));
                            } catch (Exception e) {
                                logger.warnv(
                                        e,
                                        "Failed to update cache for active report for jvmId {0}",
                                        jvmId);
                            }
                        });
    }

    @ConsumeEvent(
            value = LongRunningRequestGenerator.ARCHIVED_REPORT_COMPLETE_ADDRESS,
            blocking = true)
    public void onMessage(ArchivedReportCompletion evt) {
        var jvmId = evt.jvmId();
        var filename = evt.filename();
        getOrCreateEntry(jvmId)
                .subscribe()
                .with(
                        entry -> {
                            try {
                                recordingHelper
                                        .getArchivedRecordingInfo(jvmId, filename)
                                        .ifPresent(
                                                archivedRecording -> {
                                                    if (archivedRecording.archivedTime()
                                                            < entry.timestamp()) {
                                                        // cached data is fresher
                                                        return;
                                                    }
                                                    cache.as(CaffeineCache.class)
                                                            .put(
                                                                    jvmId,
                                                                    CompletableFuture
                                                                            .completedFuture(
                                                                                    new Entry(
                                                                                            archivedRecording
                                                                                                    .archivedTime(),
                                                                                            entry
                                                                                                    .ownerChain(),
                                                                                            evt
                                                                                                    .report())));
                                                });
                            } catch (Exception e) {
                                logger.warnv(
                                        e,
                                        "Failed to update cache for archived report {0}/{1}",
                                        jvmId,
                                        filename);
                            }
                        });
    }

    public void reset() {
        cache.invalidateAll().await().atMost(Duration.ofMillis(100));
    }

    @GET
    @Produces(MediaType.TEXT_PLAIN)
    @PermissionsAllowed(
            value = {"reports:read", "targets:read"},
            inclusive = true)
    @Operation(
            summary = "Retrieve the latest aggregate report data",
            description =
                    """
                    Retrieve the latest aggregate report data across all targets with recent automated analysis reports
                    scores. These are multi-dimensional metrics in Prometheus format.
                    """)
    public Multi<String> scrape(@QueryParam("minScore") @DefaultValue("-1") double minTargetScore) {
        if (minTargetScore < -1.0 || minTargetScore > 100.0) {
            throw new BadRequestException();
        }
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        var multis =
                cache.as(CaffeineCache.class).keySet().stream()
                        .map(k -> (String) k)
                        .filter(jvmId -> isAuthorizedForJvmId(jvmId, rawToken))
                        .map(
                                jvmId ->
                                        Multi.createFrom()
                                                .uni(getOrCreateEntry(jvmId))
                                                .filter(
                                                        e ->
                                                                e.report().values().stream()
                                                                        .anyMatch(
                                                                                r ->
                                                                                        r.getScore()
                                                                                                >= minTargetScore))
                                                .map(this::stringify))
                        .toList();
        return Multi.createBy().concatenating().streams(multis);
    }

    /**
     * Returns whether the caller holds {@code reports:read} in the namespace resolved for {@code
     * jvmId}, used to filter the multi-target scrape down to the slice the caller is authorized to
     * see. A no-op (always {@code true}) outside {@link RbacMode#OPENSHIFT}, matching the
     * short-circuit convention used by {@link
     * io.cryostat.security.rbac.AuthorizationFilteredResponseFilter} and {@link
     * io.cryostat.security.rbac.TargetScopedRequestFilter}.
     */
    boolean isAuthorizedForJvmId(String jvmId, String rawToken) {
        if (rbacConfig.mode() != RbacMode.OPENSHIFT) {
            return true;
        }
        String namespace = securityContextResolver.resolveNamespace(jvmId);
        return userAuthorizer.isAuthorized("reports", "read", namespace, rawToken);
    }

    @GET
    @Path("/{jvmId}")
    @Produces(MediaType.TEXT_PLAIN)
    @PermissionsAllowed(
            value = {"reports:read", "targets:read"},
            inclusive = true)
    @TargetScoped(permissions = {"reports:read"})
    @Operation(
            summary = "Retrieve the latest aggregate report data for the specified target",
            description =
                    """
                    Retrieve the latest aggregate report data for a given target's recent automated analysis reports
                    scores. These are multi-dimensional metrics in Prometheus format.
                    """)
    public Uni<RestResponse<String>> scrape(@RestPath String jvmId) {
        return getEntry(jvmId)
                .onItem()
                .transform(
                        e -> {
                            var builder =
                                    RestResponse.ResponseBuilder.<String>create(200)
                                            .entity(stringify(e));
                            var timestamp = e.timestamp();
                            if (timestamp > 0) {
                                builder.lastModified(Date.from(Instant.ofEpochSecond(timestamp)));
                            }
                            return builder.build();
                        });
    }

    public Uni<Entry> getEntry(String jvmId) {
        if (StringUtils.isBlank(jvmId)) {
            return Uni.createFrom().failure(NotFoundException::new);
        }
        CompletableFuture<Entry> f = cache.as(CaffeineCache.class).getIfPresent(jvmId);
        if (f == null) {
            return Uni.createFrom().failure(NotFoundException::new);
        }
        return Uni.createFrom().future(f);
    }

    private String stringify(Entry entry) {
        var sb = new StringBuilder();
        entry.report()
                .forEach(
                        (k, v) ->
                                sb.append(
                                                String.format(
                                                        "cryostat_%s_score",
                                                        k.replaceAll("[\\.\\s]+", "_")))
                                        .append(chainToLabels(entry.ownerChain()))
                                        .append(' ')
                                        .append(v.getScore())
                                        .append('\n'));
        return sb.toString();
    }

    private static String chainToLabels(List<Pair<String, String>> chain) {
        return "{"
                + String.join(
                        ", ",
                        chain.stream()
                                .map(p -> String.format("%s=\"%s\"", p.getKey(), p.getValue()))
                                .toList())
                + "}";
    }

    private static List<Pair<String, String>> ownerChain(Target target) {
        var ownerChain = new Stack<DiscoveryNode>();
        var node = target.discoveryNode;
        while (node != null && !node.nodeType.equals(BaseNodeType.UNIVERSE.getKind())) {
            ownerChain.push(node);
            node = node.parent;
        }
        var list = new ArrayList<Pair<String, String>>();
        while (!ownerChain.isEmpty()) {
            var n = ownerChain.pop();
            list.add(Pair.of(n.nodeType.toLowerCase(), n.name));
        }
        list.add(Pair.of("jvmId", target.jvmId));
        list.add(Pair.of("targetId", String.valueOf(target.id)));
        return list;
    }

    private Uni<Entry> getOrCreateEntry(String jvmId) {
        return cache.get(
                jvmId,
                k -> {
                    return QuarkusTransaction.joiningExisting()
                            .call(
                                    () -> {
                                        var target = Target.getTargetByJvmId(k);
                                        if (target.isPresent()) {
                                            return new Entry(ownerChain(target.get()));
                                        }
                                        return new Entry(getArchivedOwnerChain(k));
                                    });
                });
    }

    private List<Pair<String, String>> getArchivedOwnerChain(String jvmId) {
        try {
            var ar = AuditReaderFactory.get(em);
            @SuppressWarnings("unchecked")
            var q =
                    ar.createQuery()
                            .forRevisionsOfEntity(Target.class, false, false)
                            .add(AuditEntity.property("jvmId").eq(jvmId))
                            .addOrder(AuditEntity.revisionNumber().desc())
                            .setMaxResults(1)
                            .getResultList();
            if (!q.isEmpty()) {
                Object[] result = (Object[]) q.get(0);
                Target t = (Target) result[0];
                if (t != null) {
                    return ownerChain(t);
                }
            }
        } catch (Exception e) {
            logger.debugv("Failed to look up target from audit for jvmId: {0}", jvmId, e);
        }
        return List.of(Pair.of("jvmId", jvmId));
    }

    @SuppressFBWarnings(value = {"EI_EXPOSE_REP"})
    public record Entry(
            long timestamp,
            List<Pair<String, String>> ownerChain,
            Map<String, AnalysisResult> report) {
        public Entry {
            Objects.requireNonNull(ownerChain);
            Objects.requireNonNull(report);
            ownerChain = new ArrayList<>(ownerChain);
            report = new HashMap<>(report);
        }

        public Entry(List<Pair<String, String>> ownerChain) {
            this(0, ownerChain, Map.of());
        }
    }
}
