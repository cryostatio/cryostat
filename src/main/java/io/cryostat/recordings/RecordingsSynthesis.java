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
package io.cryostat.recordings;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import io.cryostat.recordings.ArchivedRecordings.ArchivedRecording;
import io.cryostat.recordings.LongRunningRequestGenerator.SynthesisRequest;
import io.cryostat.security.rbac.TargetScoped;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.targets.Target;
import io.cryostat.util.ResponseDispatch;

import io.quarkus.security.PermissionsAllowed;
import io.smallrye.common.annotation.Blocking;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.hibernate.envers.AuditReaderFactory;
import org.hibernate.envers.query.AuditEntity;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestQuery;

@ApplicationScoped
@Path("/api/v5/targets/{jvmId}/recordings/synthesis")
public class RecordingsSynthesis {

    @Inject RecordingHelper recordingHelper;
    @Inject EventBus bus;
    @Inject EntityManager em;
    @Inject Logger logger;
    @Inject UserAuthorizer userAuthorizer;

    @POST
    @Blocking
    @PermissionsAllowed(
            value = {"archivedrecordings:read", "archivedrecordings:write"},
            inclusive = true)
    @TargetScoped(permissions = {"archivedrecordings:write"})
    @APIResponse(
            responseCode = "200",
            description = "OK",
            content =
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(implementation = ArchivedRecording.class)))
    @APIResponse(
            responseCode = "202",
            description = "Recording synthesis accepted; the body is the job ID",
            content =
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema = @Schema(implementation = String.class, format = "uuid")))
    public Response synthesize(
            @Context HttpServerResponse response,
            @RestPath String jvmId,
            @RestQuery @Parameter(required = true) @DefaultValue("-1") long fromTimestamp,
            @RestQuery @Parameter(required = true) @DefaultValue("-1") long toTimestamp,
            @RestQuery @DefaultValue("false") boolean autoanalyze,
            @RestQuery @DefaultValue("false") boolean deleteCandidates,
            @RestQuery String tag) {

        if (deleteCandidates) {
            userAuthorizer.assertAuthorized("archivedrecordings", "delete");
        }

        // Reject values that are clearly not epoch-seconds (negative, zero, or above year 2106).
        long MAX_EPOCH_SECONDS = BigInteger.TWO.pow(32).longValueExact();
        if (fromTimestamp < 0
                || toTimestamp < 0
                || fromTimestamp > MAX_EPOCH_SECONDS
                || toTimestamp > MAX_EPOCH_SECONDS) {
            throw new BadRequestException("Timestamp out of valid epoch-seconds range");
        }
        if (fromTimestamp >= toTimestamp) {
            throw new BadRequestException();
        }

        long fromMs = Math.multiplyExact(fromTimestamp, 1000L);
        long toMs = Math.multiplyExact(toTimestamp, 1000L);

        List<ArchivedRecording> completeCandidates = new ArrayList<>();
        List<ArchivedRecording> incompleteCandidates = new ArrayList<>();
        recordingHelper.listArchivedRecordings(jvmId).stream()
                .filter(r -> !isExcluded(r, fromMs, toMs))
                .forEach(
                        r -> {
                            if (isComplete(r, fromMs, toMs)) {
                                completeCandidates.add(r);
                            } else {
                                incompleteCandidates.add(r);
                            }
                        });

        if (completeCandidates.isEmpty() && incompleteCandidates.isEmpty()) {
            throw new BadRequestException();
        }

        if (!completeCandidates.isEmpty()) {
            ArchivedRecording densest =
                    completeCandidates.stream()
                            .max(Comparator.comparingDouble(RecordingsSynthesis::density))
                            .orElseThrow();
            return Response.ok(densest).build();
        }

        if (incompleteCandidates.size() == 1) {
            return Response.ok(incompleteCandidates.get(0)).build();
        }

        String resolvedTag = resolveTag(jvmId, tag);
        String jobId = UUID.randomUUID().toString();
        incompleteCandidates.sort(Comparator.comparingLong(r -> startTimeMs(r)));
        SynthesisRequest request =
                new SynthesisRequest(
                        jobId,
                        jvmId,
                        fromMs,
                        toMs,
                        resolvedTag,
                        autoanalyze,
                        deleteCandidates,
                        incompleteCandidates);
        ResponseDispatch.onComplete(
                response,
                () -> bus.publish(LongRunningRequestGenerator.SYNTHESIS_REQUEST_ADDRESS, request));
        return Response.accepted(jobId).type(MediaType.TEXT_PLAIN).build();
    }

    private String resolveTag(String jvmId, String tagParam) {
        if (StringUtils.isNotBlank(tagParam)) {
            return tagParam;
        }
        var fromTarget = Target.getTargetByJvmId(jvmId).map(t -> t.alias);
        if (fromTarget.isPresent() && StringUtils.isNotBlank(fromTarget.get())) {
            return fromTarget.get();
        }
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
                if (t != null && StringUtils.isNotBlank(t.alias)) {
                    return t.alias;
                }
            }
        } catch (Exception e) {
            logger.debugv("Failed to look up target alias from audit for jvmId: {0}", jvmId, e);
        }
        return jvmId;
    }

    static boolean isExcluded(ArchivedRecording r, long fromMs, long toMs) {
        try {
            long startTime =
                    Long.parseLong(r.metadata().labels().get(RecordingHelper.START_TIME_LABEL));
            long duration =
                    Long.parseLong(r.metadata().labels().get(RecordingHelper.DURATION_LABEL));
            if (startTime < 0 || duration <= 0) return true;
            long endTime = Math.addExact(startTime, duration);
            return endTime <= fromMs || startTime >= toMs;
        } catch (Exception e) {
            return true;
        }
    }

    static boolean isComplete(ArchivedRecording r, long fromMs, long toMs) {
        try {
            long startTime =
                    Long.parseLong(r.metadata().labels().get(RecordingHelper.START_TIME_LABEL));
            long duration =
                    Long.parseLong(r.metadata().labels().get(RecordingHelper.DURATION_LABEL));
            if (startTime < 0 || duration <= 0) return false;
            long endTime = Math.addExact(startTime, duration);
            return startTime <= fromMs && endTime >= toMs;
        } catch (Exception e) {
            return false;
        }
    }

    static double density(ArchivedRecording r) {
        try {
            long duration =
                    Long.parseLong(r.metadata().labels().get(RecordingHelper.DURATION_LABEL));
            if (duration <= 0) return 0.0;
            return (double) r.size() / duration;
        } catch (Exception e) {
            return 0.0;
        }
    }

    static long startTimeMs(ArchivedRecording r) {
        try {
            return Long.parseLong(r.metadata().labels().get(RecordingHelper.START_TIME_LABEL));
        } catch (Exception e) {
            return 0L;
        }
    }
}
