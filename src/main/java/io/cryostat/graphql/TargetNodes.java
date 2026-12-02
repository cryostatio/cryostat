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
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.openjdk.jmc.flightrecorder.rules.Severity;

import io.cryostat.asyncprofiler.AsyncProfilerHelper;
import io.cryostat.core.net.JFRConnection;
import io.cryostat.core.reports.InterruptibleReportGenerator.AnalysisResult;
import io.cryostat.diagnostic.Diagnostics.HeapDump;
import io.cryostat.diagnostic.Diagnostics.ThreadDump;
import io.cryostat.diagnostic.Diagnostics.UnifiedLog;
import io.cryostat.diagnostic.DiagnosticsHelper;
import io.cryostat.discovery.DiscoveryNode;
import io.cryostat.graphql.ActiveRecordings.ActiveRecordingsFilter;
import io.cryostat.graphql.ArchivedRecordings.ArchivedRecordingsFilter;
import io.cryostat.graphql.AsyncProfilerGraphQL.AsyncProfilerFilter;
import io.cryostat.graphql.HeapDumpGraphQL.HeapDumpsFilter;
import io.cryostat.graphql.RootNode.DiscoveryNodeFilter;
import io.cryostat.graphql.ThreadDumpGraphQL.ThreadDumpsFilter;
import io.cryostat.libcryostat.net.MBeanMetrics;
import io.cryostat.recordings.ActiveRecording;
import io.cryostat.recordings.ArchivedRecordings.ArchivedRecording;
import io.cryostat.recordings.RecordingHelper;
import io.cryostat.reports.AnalysisReportAggregator;
import io.cryostat.security.rbac.NamespaceAuthorizationHelper;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.security.rbac.graphql.NamespaceScoped;
import io.cryostat.security.rbac.graphql.RequiresPermission;
import io.cryostat.targets.AgentClient.AsyncProfile;
import io.cryostat.targets.Target;
import io.cryostat.targets.TargetConnectionManager;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import graphql.schema.DataFetchingEnvironment;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.smallrye.graphql.api.Context;
import io.smallrye.graphql.api.Nullable;
import io.smallrye.mutiny.Uni;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.ForbiddenException;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.microprofile.graphql.DefaultValue;
import org.eclipse.microprofile.graphql.Description;
import org.eclipse.microprofile.graphql.GraphQLApi;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.eclipse.microprofile.graphql.Ignore;
import org.eclipse.microprofile.graphql.NonNull;
import org.eclipse.microprofile.graphql.Query;
import org.eclipse.microprofile.graphql.Source;
import org.hibernate.Hibernate;
import org.hibernate.envers.AuditReader;
import org.hibernate.envers.AuditReaderFactory;
import org.hibernate.envers.query.AuditEntity;
import org.jboss.logging.Logger;

@GraphQLApi
public class TargetNodes {

    @Inject RecordingHelper recordingHelper;
    @Inject TargetConnectionManager connectionManager;
    @Inject AnalysisReportAggregator reportAggregator;
    @Inject DiagnosticsHelper diagnosticsHelper;
    @Inject AsyncProfilerHelper asyncProfilerHelper;
    @Inject EntityManager em;
    @Inject Logger logger;
    @Inject UserAuthorizer userAuthorizer;
    @Inject NamespaceAuthorizationHelper namespaceAuthorizationHelper;

    @Query("targetNodes")
    @RequiresPermission({"targets:read", "discoverynodes:read"})
    @Description("Get the Target discovery nodes, i.e. the leaf nodes of the discovery tree")
    public List<DiscoveryNode> getTargetNodes(
            DiscoveryNodeFilter filter,
            @Nullable
                    @DefaultValue("false")
                    @Description(
                            "Query historical targets from audit log. This is more expensive and"
                                    + " should only be used when historical data is needed.")
                    boolean useAuditLog) {
        return QuarkusTransaction.requiringNew()
                .call(
                        () -> {
                            List<Target> targets;
                            if (useAuditLog) {
                                targets = queryAuditLogTargets();
                            } else {
                                // TODO do this filtering at the database query level as much as
                                // possible. As is, this will load the entire discovery tree out of
                                // the database, then perform the filtering at the application
                                // level.
                                targets = Target.<Target>findAll().stream().toList();
                            }

                            var nodes =
                                    targets.stream()
                                            // FIXME filtering by distinct JVM ID breaks clients
                                            // that expect to be able to use a different connection
                                            // URL (in the node filter or for client-side filtering)
                                            // than the one we end up selecting for here.
                                            // .filter(distinctWith(t -> t.jvmId))
                                            .map(t -> t.discoveryNode)
                                            .filter(Objects::nonNull)
                                            .toList();
                            // Initialize target field while transaction is active to prevent
                            // LazyInitializationException when GraphQL field resolvers access it
                            nodes.forEach(
                                    n -> {
                                        if (n.target != null) {
                                            Hibernate.initialize(n.target);
                                        }
                                    });
                            return nodes.stream()
                                    .filter(n -> filter == null ? true : filter.test(n))
                                    .filter(
                                            n ->
                                                    n.target == null
                                                            || namespaceAuthorizationHelper
                                                                    .isAuthorizedForJvmId(
                                                                            n.target.jvmId,
                                                                            "targets",
                                                                            "read"))
                                    .toList();
                        });
    }

    @Transactional
    @RequiresPermission({"targets:read", "activerecordings:read"})
    @NamespaceScoped
    @Description("Retrieve a list of active recordings currently available on the target")
    public ActiveRecordings activeRecordings(
            @Source Target target, @Nullable ActiveRecordingsFilter filter) {
        var fTarget = Target.getTargetById(target.id);
        var recordings = new ActiveRecordings();
        if (StringUtils.isNotBlank(fTarget.jvmId)) {
            recordings.data =
                    recordingHelper.listActiveRecordings(fTarget).stream()
                            .filter(r -> filter == null || filter.test(r))
                            .toList();
            recordings.aggregate = RecordingAggregateInfo.fromActive(recordings.data);
        }
        return recordings;
    }

    @RequiresPermission({"targets:read", "archivedrecordings:read"})
    @NamespaceScoped
    @Description("Retrieve a list of archived recordings belonging to the target")
    public ArchivedRecordings archivedRecordings(
            @Source Target target, @Nullable ArchivedRecordingsFilter filter) {
        var fTarget = Target.getTargetById(target.id);
        var recordings = new ArchivedRecordings();
        if (StringUtils.isNotBlank(fTarget.jvmId)) {
            recordings.data =
                    recordingHelper.listArchivedRecordings(fTarget).stream()
                            .filter(r -> filter == null || filter.test(r))
                            .toList();
            recordings.aggregate = RecordingAggregateInfo.fromArchived(recordings.data);
        }
        return recordings;
    }

    @RequiresPermission({"targets:read", "asyncprofiler:read"})
    @NamespaceScoped
    @Description("Retrieve a list of async profiles belonging to the target")
    public AsyncProfiles asyncProfiles(
            @Source Target target, @Nullable AsyncProfilerFilter filter) {
        var fTarget = Target.getTargetById(target.id);
        var asyncProfiles = new AsyncProfiles();
        asyncProfiles.data =
                asyncProfilerHelper.getProfiles(fTarget).await().indefinitely().stream()
                        .filter(t -> filter == null || filter.test(t))
                        .toList();
        asyncProfiles.aggregate = AsyncProfileAggregateInfo.fromArchived(asyncProfiles.data);
        return asyncProfiles;
    }

    @RequiresPermission({"targets:read", "threaddumps:read"})
    @NamespaceScoped
    @Description("Retrieve a list of thread dumps belonging to the target")
    public ThreadDumps threadDumps(@Source Target target, @Nullable ThreadDumpsFilter filter) {
        var fTarget = Target.getTargetById(target.id);
        var threadDumps = new ThreadDumps();
        if (StringUtils.isNotBlank(fTarget.jvmId)) {
            threadDumps.data =
                    diagnosticsHelper.getThreadDumps(fTarget).stream()
                            .filter(t -> filter == null || filter.test(t))
                            .toList();
            threadDumps.aggregate = ThreadDumpAggregateInfo.fromArchived(threadDumps.data);
        }
        return threadDumps;
    }

    @RequiresPermission({"targets:read", "heapdumps:read"})
    @NamespaceScoped
    @Description("Retrieve a list of heap dumps belonging to the target")
    public HeapDumps heapDumps(@Source Target target, @Nullable HeapDumpsFilter filter) {
        var fTarget = Target.getTargetById(target.id);
        var heapDumps = new HeapDumps();
        if (StringUtils.isNotBlank(fTarget.jvmId)) {
            heapDumps.data =
                    diagnosticsHelper.getHeapDumps(fTarget).stream()
                            .filter(t -> filter == null || filter.test(t))
                            .toList();
            heapDumps.aggregate = HeapDumpAggregateInfo.fromArchived(heapDumps.data);
        }
        return heapDumps;
    }

    @RequiresPermission({"targets:read", "unifiedlogs:read"})
    @NamespaceScoped
    @Description("Retrieve a list of unified logs belonging to the target")
    public UnifiedLogs unifiedLogs(
            @Source Target target, @Nullable UnifiedLogsGraphQL.UnifiedLogsFilter filter) {
        var fTarget = Target.getTargetById(target.id);
        var unifiedLogs = new UnifiedLogs();
        if (StringUtils.isNotBlank(fTarget.jvmId)) {
            unifiedLogs.data =
                    diagnosticsHelper.getUnifiedLogs(fTarget).stream()
                            .filter(t -> filter == null || filter.test(t))
                            .toList();
            unifiedLogs.aggregate = UnifiedLogAggregateInfo.fromArchived(unifiedLogs.data);
        }
        return unifiedLogs;
    }

    @RequiresPermission({"targets:read", "reports:read"})
    @NamespaceScoped
    @Description(
            """
            Retrieve an automated analysis report from the selected target(s). If there is no report currently
            available then this request will not cause a report to be generated, and instead it will return an empty
            result. Report generation may be an expensive operation, especially if many reports are to be generated at
            once, and should not be triggered by broad GraphQL selections.
            """)
    public Uni<Report> report(@Source Target target, @Nullable ReportFilter filter) {
        var fTarget = Target.getTargetById(target.id);
        return reportAggregator
                .getEntry(fTarget.jvmId)
                .onItem()
                .transform(
                        e -> {
                            var report = new Report();
                            report.lastUpdated = e.timestamp();
                            report.data =
                                    e.report().entrySet().stream()
                                            .filter(r -> filter == null || filter.test(r))
                                            .collect(
                                                    Collectors.toMap(
                                                            Entry<String, AnalysisResult>::getKey,
                                                            Entry<String, AnalysisResult>
                                                                    ::getValue));
                            report.aggregate = ReportAggregateInfo.from(report.data);
                            return report;
                        })
                .onFailure()
                .recoverWithItem(Report::new);
    }

    @Transactional
    @RequiresPermission("targets:read")
    @NamespaceScoped
    @Description("Get the active and archived recordings belonging to this target")
    public Recordings recordings(@Source Target target, Context context) throws Exception {
        var fTarget = Target.getTargetById(target.id);
        var recordings = new Recordings();
        if (StringUtils.isBlank(fTarget.jvmId)) {
            return recordings;
        }
        var dfe = context.unwrap(DataFetchingEnvironment.class);
        var requestedFields =
                dfe.getSelectionSet().getFields().stream().map(field -> field.getName()).toList();

        if (requestedFields.contains("active")) {
            try {
                userAuthorizer.assertAuthorized("activerecordings", "read");
            } catch (ForbiddenException e) {
                throw new GraphQLException(
                        "Forbidden: insufficient permissions",
                        GraphQLException.ExceptionType.ExecutionAborted);
            }
            recordings.active = new ActiveRecordings();
            recordings.active.data = recordingHelper.listActiveRecordings(fTarget);
            recordings.active.aggregate = RecordingAggregateInfo.fromActive(recordings.active.data);
        }

        if (requestedFields.contains("archived")) {
            try {
                userAuthorizer.assertAuthorized("archivedrecordings", "read");
            } catch (ForbiddenException e) {
                throw new GraphQLException(
                        "Forbidden: insufficient permissions",
                        GraphQLException.ExceptionType.ExecutionAborted);
            }
            recordings.archived = new ArchivedRecordings();
            recordings.archived.data = recordingHelper.listArchivedRecordings(fTarget);
            recordings.archived.aggregate =
                    RecordingAggregateInfo.fromArchived(recordings.archived.data);
        }

        return recordings;
    }

    @RequiresPermission("targets:read")
    @NamespaceScoped
    @Description("Get live MBean metrics snapshot from the specified Target")
    public MBeanMetrics mbeanMetrics(@Source Target target) {
        var fTarget = Target.getTargetById(target.id);
        return connectionManager.executeConnectedTask(fTarget, JFRConnection::getMBeanMetrics);
    }

    private List<Target> queryAuditLogTargets() {
        try {
            AuditReader ar = AuditReaderFactory.get(em);

            // Get all unique jvmIds from audit history using native SQL
            @SuppressWarnings("unchecked")
            List<String> jvmIds =
                    em.createNativeQuery(
                                    "SELECT DISTINCT jvmId FROM Target_AUD WHERE jvmId IS NOT"
                                            + " NULL")
                            .getResultList();

            // For each jvmId, get the most recent Target and manually reconstruct its DiscoveryNode
            List<Target> historicalTargets = new ArrayList<>();
            for (String jvmId : jvmIds) {
                if (StringUtils.isNotBlank(jvmId)) {
                    Target target = getLatestTargetFromAudit(ar, jvmId);
                    if (target != null) {
                        // Manually get the DiscoveryNode to avoid lazy loading issues
                        DiscoveryNode node = getDiscoveryNodeFromAudit(ar, target);
                        if (node != null) {
                            // Set up the bidirectional relationship
                            node.target = target;
                            target.discoveryNode = node;
                            // Clear parent and children to prevent further lazy loading
                            node.parent = null;
                            node.children = new ArrayList<>();
                            historicalTargets.add(target);
                        }
                    }
                }
            }
            return historicalTargets;
        } catch (Exception e) {
            logger.debug("Error querying audit log", e);
            return List.of();
        }
    }

    private Target getLatestTargetFromAudit(AuditReader ar, String jvmId) {
        try {
            @SuppressWarnings("unchecked")
            var q =
                    ar.createQuery()
                            .forRevisionsOfEntity(Target.class, false, true)
                            .add(AuditEntity.property("jvmId").eq(jvmId))
                            .add(
                                    AuditEntity.revisionType()
                                            .ne(org.hibernate.envers.RevisionType.DEL))
                            .addOrder(AuditEntity.revisionNumber().desc())
                            .setMaxResults(1)
                            .getResultList();
            if (!q.isEmpty()) {
                Object[] result = (Object[]) q.get(0);
                return (Target) result[0];
            }
        } catch (Exception e) {
            logger.warn("Failed to get Target from audit for jvmId: " + jvmId, e);
        }
        return null;
    }

    private DiscoveryNode getDiscoveryNodeFromAudit(AuditReader ar, Target target) {
        try {
            // Get ALL revisions of this Target to find when the DiscoveryNode was set
            // The Target may be created first with null discoveryNode, then updated later
            @SuppressWarnings("unchecked")
            List<Object[]> targetRevisions =
                    em.createNativeQuery(
                                    "SELECT discoveryNode, REV FROM Target_AUD WHERE id = :id AND"
                                            + " discoveryNode IS NOT NULL ORDER BY REV DESC")
                            .setParameter("id", target.id)
                            .getResultList();

            if (!targetRevisions.isEmpty()) {
                Object[] latestWithNode = targetRevisions.get(0);
                UUID nodeId = (UUID) latestWithNode[0];
                // Now get the DiscoveryNode from audit history
                @SuppressWarnings("unchecked")
                var q =
                        ar.createQuery()
                                .forRevisionsOfEntity(DiscoveryNode.class, false, true)
                                .add(AuditEntity.id().eq(nodeId))
                                .add(
                                        AuditEntity.revisionType()
                                                .ne(org.hibernate.envers.RevisionType.DEL))
                                .addOrder(AuditEntity.revisionNumber().desc())
                                .setMaxResults(1)
                                .getResultList();
                if (!q.isEmpty()) {
                    Object[] revisionResult = (Object[]) q.get(0);
                    return (DiscoveryNode) revisionResult[0];
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to get DiscoveryNode from audit for target: " + target.id, e);
        }
        return null;
    }

    public static class Recordings {
        // @Ignore these two from the GraphQL schema generation because we override the definition
        // in the ArchivedRecordings and ActiveRecordings classes so that we can apply input
        // filtering, and those accessor overrides conflict with the schema generator
        public @NonNull @Ignore ActiveRecordings active = new ActiveRecordings();
        public @NonNull @Ignore ArchivedRecordings archived = new ArchivedRecordings();
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class ActiveRecordings {
        public @NonNull List<ActiveRecording> data = new ArrayList<>();
        public @NonNull RecordingAggregateInfo aggregate = RecordingAggregateInfo.fromActive(data);
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class ArchivedRecordings {
        public @NonNull List<ArchivedRecording> data = new ArrayList<>();
        public @NonNull RecordingAggregateInfo aggregate =
                RecordingAggregateInfo.fromArchived(data);
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class AsyncProfiles {
        public @NonNull List<AsyncProfile> data = new ArrayList<>();
        public @NonNull AsyncProfileAggregateInfo aggregate =
                AsyncProfileAggregateInfo.fromArchived(data);
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class AsyncProfileAggregateInfo {
        public @NonNull @Description("The number of elements in this collection") long count;
        public @NonNull @Description(
                "The sum of sizes of elements in this collection, or 0 if not applicable") long
                size;

        public AsyncProfileAggregateInfo(long count, long size) {
            this.count = count;
            this.size = size;
        }

        public static AsyncProfileAggregateInfo empty() {
            return new AsyncProfileAggregateInfo(0, 0);
        }

        public static AsyncProfileAggregateInfo fromArchived(List<AsyncProfile> asyncProfiles) {
            return new AsyncProfileAggregateInfo(
                    asyncProfiles.size(),
                    asyncProfiles.stream().mapToLong(AsyncProfile::size).sum());
        }
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class ThreadDumps {
        public @NonNull List<ThreadDump> data = new ArrayList<>();
        public @NonNull ThreadDumpAggregateInfo aggregate =
                ThreadDumpAggregateInfo.fromArchived(data);
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class ThreadDumpAggregateInfo {
        public @NonNull @Description("The number of elements in this collection") long count;
        public @NonNull @Description(
                "The sum of sizes of elements in this collection, or 0 if not applicable") long
                size;

        public ThreadDumpAggregateInfo(long count, long size) {
            this.count = count;
            this.size = size;
        }

        public static ThreadDumpAggregateInfo empty() {
            return new ThreadDumpAggregateInfo(0, 0);
        }

        public static ThreadDumpAggregateInfo fromArchived(List<ThreadDump> threadDumps) {
            return new ThreadDumpAggregateInfo(
                    threadDumps.size(), threadDumps.stream().mapToLong(ThreadDump::size).sum());
        }
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class HeapDumps {
        public @NonNull List<HeapDump> data = new ArrayList<>();
        public @NonNull HeapDumpAggregateInfo aggregate = HeapDumpAggregateInfo.fromArchived(data);
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class HeapDumpAggregateInfo {
        public @NonNull @Description("The number of elements in this collection") long count;
        public @NonNull @Description(
                "The sum of sizes of elements in this collection, or 0 if not applicable") long
                size;

        public HeapDumpAggregateInfo(long count, long size) {
            this.count = count;
            this.size = size;
        }

        public static HeapDumpAggregateInfo empty() {
            return new HeapDumpAggregateInfo(0, 0);
        }

        public static HeapDumpAggregateInfo fromArchived(List<HeapDump> heapDumps) {
            return new HeapDumpAggregateInfo(
                    heapDumps.size(), heapDumps.stream().mapToLong(HeapDump::size).sum());
        }
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class UnifiedLogs {
        public @NonNull List<UnifiedLog> data = new ArrayList<>();
        public @NonNull UnifiedLogAggregateInfo aggregate =
                UnifiedLogAggregateInfo.fromArchived(data);
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class UnifiedLogAggregateInfo {
        public @NonNull @Description("The number of elements in this collection") long count;
        public @NonNull @Description(
                "The sum of sizes of elements in this collection, or 0 if not applicable") long
                size;

        public UnifiedLogAggregateInfo(long count, long size) {
            this.count = count;
            this.size = size;
        }

        public static UnifiedLogAggregateInfo empty() {
            return new UnifiedLogAggregateInfo(0, 0);
        }

        public static UnifiedLogAggregateInfo fromArchived(List<UnifiedLog> unifiedLogs) {
            return new UnifiedLogAggregateInfo(
                    unifiedLogs.size(), unifiedLogs.stream().mapToLong(UnifiedLog::size).sum());
        }
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class Report {
        public @NonNull Map<String, AnalysisResult> data = new HashMap<>();
        public @NonNull ReportAggregateInfo aggregate = ReportAggregateInfo.from(data);
        public long lastUpdated = 0;
    }

    @SuppressFBWarnings(value = "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD")
    public static class RecordingAggregateInfo {
        public @NonNull @Description("The number of elements in this collection") long count;
        public @NonNull @Description(
                "The sum of sizes of elements in this collection, or 0 if not applicable") long
                size;

        private RecordingAggregateInfo(long count, long size) {
            this.count = count;
            this.size = size;
        }

        public static RecordingAggregateInfo empty() {
            return new RecordingAggregateInfo(0, 0);
        }

        public static RecordingAggregateInfo fromActive(List<ActiveRecording> recordings) {
            return new RecordingAggregateInfo(recordings.size(), 0);
        }

        public static RecordingAggregateInfo fromArchived(List<ArchivedRecording> recordings) {
            return new RecordingAggregateInfo(
                    recordings.size(),
                    recordings.stream().mapToLong(ArchivedRecording::size).sum());
        }
    }

    public static class ReportAggregateInfo {
        public @NonNull @Description("The number of elements in this collection") long count;
        public @NonNull @Description("The maximum value in this collection") double max;

        private ReportAggregateInfo(long count, double max) {
            this.count = count;
            this.max = max;
        }

        public static ReportAggregateInfo empty() {
            return new ReportAggregateInfo(0, Severity.NA.getLimit());
        }

        public static ReportAggregateInfo from(Map<String, AnalysisResult> report) {
            return new ReportAggregateInfo(
                    report.size(),
                    report.values().stream()
                            .collect(
                                    Collectors.maxBy(
                                            Comparator.comparingDouble(AnalysisResult::getScore)))
                            .map(AnalysisResult::getScore)
                            .orElse(Severity.NA.getLimit()));
        }
    }

    public static class ReportFilter implements Predicate<Map.Entry<String, AnalysisResult>> {
        public @Nullable String id;
        public @Nullable List<String> ids;
        public @Nullable String notId;
        public @Nullable List<String> notIds;
        public @Nullable String topic;
        public @Nullable List<String> topics;
        public @Nullable String notTopic;
        public @Nullable List<String> notTopics;

        @Override
        public boolean test(Map.Entry<String, AnalysisResult> e) {
            Predicate<Map.Entry<String, AnalysisResult>> matchesId =
                    r -> id == null || Objects.equals(id, r.getKey());
            Predicate<Map.Entry<String, AnalysisResult>> matchesIds =
                    r -> ids == null || ids.contains(r.getKey());

            Predicate<Map.Entry<String, AnalysisResult>> matchesNotId =
                    r -> notId == null || !Objects.equals(notId, r.getKey());
            Predicate<Map.Entry<String, AnalysisResult>> matchesNotIds =
                    r -> notIds == null || !notIds.contains(r.getKey());

            Predicate<Map.Entry<String, AnalysisResult>> matchesTopic =
                    r -> topic == null || Objects.equals(topic, r.getValue().getTopic());
            Predicate<Map.Entry<String, AnalysisResult>> matchesTopics =
                    r -> topics == null || topics.contains(r.getValue().getTopic());

            Predicate<Map.Entry<String, AnalysisResult>> matchesNotTopic =
                    r -> notTopic == null || !Objects.equals(notTopic, r.getValue().getTopic());
            Predicate<Map.Entry<String, AnalysisResult>> matchesNotTopics =
                    r -> notTopics == null || !notTopics.contains(r.getValue().getTopic());

            return List.of(
                            matchesId,
                            matchesIds,
                            matchesNotId,
                            matchesNotIds,
                            matchesTopic,
                            matchesTopics,
                            matchesNotTopic,
                            matchesNotTopics)
                    .stream()
                    .reduce(x -> true, Predicate::and)
                    .test(e);
        }
    }
}
