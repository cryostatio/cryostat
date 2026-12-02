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
package io.cryostat.asyncprofiler;

import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import io.cryostat.security.rbac.TargetScoped;
import io.cryostat.targets.AgentClient.AsyncProfile;
import io.cryostat.targets.AgentClient.AsyncProfilerStatus;
import io.cryostat.targets.AgentClient.ProfilerStatus;
import io.cryostat.targets.AgentClient.StartProfileRequest;
import io.cryostat.targets.AgentConnection;
import io.cryostat.targets.Target;
import io.cryostat.targets.TargetConnectionManager;
import io.cryostat.util.HttpMimeType;
import io.cryostat.ws.MessagingServer;
import io.cryostat.ws.Notification;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.security.PermissionsAllowed;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.mutiny.Uni;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.NoResultException;
import jakarta.persistence.PersistenceException;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.HttpHeaders;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.hibernate.ObjectDeletedException;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestResponse;
import org.jboss.resteasy.reactive.RestResponse.ResponseBuilder;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;

@Path("/api/v5/targets/{jvmId}/async-profiler")
public class AsyncProfiler {

    public static final String ASYNC_PROFILER_CREATED = "AsyncProfilerCreated";
    public static final String ASYNC_PROFILER_STOPPED = "AsyncProfilerStopped";
    public static final String ASYNC_PROFILER_DELETED = "AsyncProfilerDeleted";

    public enum AsyncProfilerEventCategory {
        CREATED(ASYNC_PROFILER_CREATED),
        STOPPED(ASYNC_PROFILER_STOPPED),
        DELETED(ASYNC_PROFILER_DELETED),
        ;

        private final String category;

        private AsyncProfilerEventCategory(String category) {
            this.category = category;
        }

        public String category() {
            return category;
        }
    }

    @Inject TargetConnectionManager tcm;
    @Inject AsyncProfilerHelper helper;
    @Inject Scheduler scheduler;
    @Inject EventBus bus;
    @Inject Logger logger;

    void onStop(@Observes ShutdownEvent evt) throws SchedulerException {
        scheduler.shutdown();
    }

    @POST
    @Blocking
    @Transactional
    @PermissionsAllowed(
            value = {"targets:read", "asyncprofiler:write"},
            inclusive = true)
    @TargetScoped(permissions = {"asyncprofiler:write"})
    @Operation(summary = "Create a new async-profiler profile on the specified target")
    public Uni<String> create(@RestPath String jvmId, StartProfileRequest req) {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        Duration duration = Duration.ofSeconds(req.duration());

        return helper.createAsyncProfile(target, req.events(), duration);
    }

    @GET
    @Path("/{profileId}")
    @Blocking
    @PermissionsAllowed(
            value = {"targets:read", "asyncprofiler:read"},
            inclusive = true)
    @TargetScoped(permissions = {"asyncprofiler:read"})
    @Operation(summary = "Download an async-profiler binary file in JFR format")
    public RestResponse<InputStream> get(@RestPath String jvmId, @RestPath String profileId)
            throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        return ResponseBuilder.<InputStream>ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        String.format(
                                "attachment; filename=\"%s_%s.asprof.jfr\"",
                                target.alias, profileId))
                .header(HttpHeaders.CONTENT_TYPE, HttpMimeType.OCTET_STREAM.mime())
                .entity(helper.getAsyncProfile(target, profileId))
                .build();
    }

    @GET
    @Path("/status")
    @Blocking
    @PermissionsAllowed(
            value = {"targets:read", "asyncprofiler:read"},
            inclusive = true)
    @TargetScoped(permissions = {"asyncprofiler:read"})
    @Operation(summary = "Get specified target's async-profiler status")
    public Uni<AsyncProfilerStatus> getStatus(@RestPath String jvmId) throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        return helper.getStatus(target);
    }

    @GET
    @Blocking
    @Transactional
    @PermissionsAllowed(
            value = {"targets:read", "asyncprofiler:read"},
            inclusive = true)
    @TargetScoped(permissions = {"asyncprofiler:read"})
    @Operation(summary = "List existing async-profiler profiles on the specified target")
    public Uni<List<AsyncProfile>> list(@RestPath String jvmId) throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        return helper.getProfiles(target);
    }

    @DELETE
    @Transactional
    @Blocking
    @Path("/{profileId}")
    @PermissionsAllowed(
            value = {"targets:read", "asyncprofiler:delete"},
            inclusive = true)
    @TargetScoped(permissions = {"asyncprofiler:delete"})
    @Operation(summary = "Delete an async-profiler profile from the specified target")
    public Uni<Void> delete(@RestPath String jvmId, @RestPath String profileId) throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        return helper.deleteProfile(target, profileId);
    }

    interface AgentConnectedTask<T> {
        T execute(AgentConnection connection) throws Exception;
    }

    @SuppressFBWarnings("EI_EXPOSE_REP")
    public record AsyncProfilerEvent(
            AsyncProfiler.AsyncProfilerEventCategory category, Payload payload) {
        public AsyncProfilerEvent {
            Objects.requireNonNull(category);
            Objects.requireNonNull(payload);
        }

        public record Payload(Target target, String id, long duration) {
            public Payload {
                Objects.requireNonNull(target);
                Objects.requireNonNull(id);
                Objects.requireNonNull(duration);
            }

            public static Payload of(Target target, String id, Duration duration) {
                return new Payload(target, id, duration.toSeconds());
            }

            public static Payload of(Target target, String id, long duration) {
                return new Payload(target, id, duration);
            }
        }
    }

    @DisallowConcurrentExecution
    static class AsyncProfilerUpdateJob implements Job {

        @Inject EventBus bus;
        @Inject Scheduler scheduler;
        @Inject TargetConnectionManager tcm;
        @Inject Logger logger;

        @Override
        public void execute(JobExecutionContext context) throws JobExecutionException {
            Target target;
            try {
                target =
                        QuarkusTransaction.requiringNew()
                                .call(
                                        () ->
                                                Target.getTargetById(
                                                        UUID.fromString(
                                                                context.getMergedJobDataMap()
                                                                        .getString("targetId"))));
            } catch (NoResultException | ObjectDeletedException e) {
                // target disappeared in the meantime. No big deal.
                logger.debug(e);
                JobExecutionException ex = new JobExecutionException(e);
                ex.setRefireImmediately(false);
                ex.setUnscheduleFiringTrigger(true);
                throw ex;
            } catch (PersistenceException e) {
                JobExecutionException ex = new JobExecutionException(e);
                ex.setRefireImmediately(false);
                throw ex;
            }
            String id = context.getMergedJobDataMap().getString("id");
            long duration = context.getMergedJobDataMap().getLong("duration");
            tcm.executeConnectedTaskUni(
                            target, conn -> ((AgentConnection) conn).asyncProfilerStatus())
                    .subscribe()
                    .with(
                            s -> {
                                if (s.status().equals(ProfilerStatus.STOPPED)) {
                                    QuarkusTransaction.joiningExisting()
                                            .run(
                                                    () ->
                                                            AsyncProfilerRecording
                                                                    .<AsyncProfilerRecording>find(
                                                                            "target.id = ?1 and"
                                                                                + " profileId = ?2",
                                                                            target.id,
                                                                            id)
                                                                    .firstResultOptional()
                                                                    .ifPresent(
                                                                            apr -> {
                                                                                apr.markStopped();
                                                                                apr.persist();
                                                                            }));

                                    var payload =
                                            AsyncProfilerEvent.Payload.of(target, id, duration);
                                    notify(
                                            new AsyncProfilerEvent(
                                                    AsyncProfiler.AsyncProfilerEventCategory
                                                            .STOPPED,
                                                    payload));
                                    cancelJob(context);
                                }
                            },
                            t -> {
                                logger.error(t);
                                cancelJob(context);
                            });
        }

        void cancelJob(JobExecutionContext context) {
            try {
                scheduler.deleteJob(context.getTrigger().getJobKey());
            } catch (SchedulerException se) {
                logger.error(se);
            }
        }

        void notify(AsyncProfilerEvent event) {
            bus.publish(
                    MessagingServer.class.getName(),
                    new Notification(event.category().category(), event.payload()));
        }
    }
}
