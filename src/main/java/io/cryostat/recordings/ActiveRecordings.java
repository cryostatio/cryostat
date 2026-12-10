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

import java.io.InputStream;
import java.io.Serializable;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import io.cryostat.ConfigProperties;
import io.cryostat.libcryostat.templates.Template;
import io.cryostat.libcryostat.templates.TemplateType;
import io.cryostat.recordings.LongRunningRequestGenerator.ArchiveRequest;
import io.cryostat.recordings.LongRunningRequestGenerator.GrafanaActiveUploadRequest;
import io.cryostat.recordings.RecordingHelper.RecordingOptions;
import io.cryostat.recordings.RecordingHelper.RecordingReplace;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.targets.Target;
import io.cryostat.util.KeyValue;
import io.cryostat.util.ResponseDispatch;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.quarkus.security.PermissionsAllowed;
import io.smallrye.common.annotation.Blocking;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType;
import org.eclipse.microprofile.openapi.annotations.headers.Header;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestResponse;
import org.jboss.resteasy.reactive.RestResponse.ResponseBuilder;

@Path("/api/v5/targets/{jvmId}/recordings")
public class ActiveRecordings {

    @Inject ObjectMapper mapper;
    @Inject RecordingHelper recordingHelper;
    @Inject LongRunningRequestGenerator generator;
    @Inject EventBus bus;
    @Inject Logger logger;
    @Inject UserAuthorizer userAuthorizer;

    @ConfigProperty(name = ConfigProperties.CONNECTIONS_FAILED_TIMEOUT)
    Duration connectionFailedTimeout;

    @GET
    @Blocking
    @Transactional
    @PermissionsAllowed(
            value = {"targets:read", "discoverynodes:read", "activerecordings:read"},
            inclusive = true)
    @Operation(
            summary = "List active recordings on the specified target",
            description =
                    """
                    Retrieve a list of active recordings currently present on the specified target. This may initiate
                    a new remote connection to the target to update Cryostat's model of available recordings.
                    """)
    public List<LinkedRecordingDescriptor> list(@RestPath String jvmId) throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        return recordingHelper.listActiveRecordings(target).stream()
                .map(recordingHelper::toExternalForm)
                .toList();
    }

    @GET
    @Blocking
    @Path("/{remoteId}")
    @PermissionsAllowed(
            value = {"targets:read", "activerecordings:read"},
            inclusive = true)
    @Operation(
            summary = "Download a Flight Recording binary file",
            description =
                    """
                    Given a recording ID and a remote recording ID within that target, Cryostat will open a remote
                    connection to the target and pipe back a data stream containing the Flight Recording binary file
                    format for that recording. The client can feed this data to other tooling which ingests the JFR
                    binary file format.
                    """)
    @APIResponse(
            responseCode = "308",
            description =
                    "The object exists and presigned downloads are enabled; follow the Location"
                            + " header to download it",
            headers =
                    @Header(
                            name = "Location",
                            description = "URL from which the object can be downloaded",
                            schema = @Schema(type = SchemaType.STRING, format = "uri")))
    @APIResponse(
            responseCode = "200",
            description =
                    "The object is streamed directly in the response body (presigned downloads"
                            + " disabled)",
            content = @Content(mediaType = MediaType.APPLICATION_OCTET_STREAM))
    public RestResponse<InputStream> download(@RestPath String jvmId, @RestPath long remoteId)
            throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        var recording =
                target.activeRecordings.stream()
                        .filter(r -> r.remoteId == remoteId)
                        .findFirst()
                        .orElseThrow();
        return ResponseBuilder.<InputStream>create(RestResponse.Status.PERMANENT_REDIRECT)
                .location(URI.create(String.format("/api/v5/active-download/%s", recording.id)))
                .build();
    }

    @PATCH
    @Transactional
    @Blocking
    @Path("/{remoteId}")
    @PermissionsAllowed(
            value = {"targets:read", "activerecordings:write"},
            inclusive = true)
    @Operation(
            summary = "Update a remote recording on the specified target",
            description =
                    """
                    Remote recordings can be stopped by sending the request body "stop", or copied to archives by
                    sending the request body "save". The body is case-insensitive.
                    """)
    @APIResponse(
            responseCode = "200",
            description = "Recording archival requested; the body is the job ID for save",
            content =
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema = @Schema(implementation = String.class, format = "uuid")))
    @APIResponse(responseCode = "204", description = "Recording stopped; the response has no body")
    public String patch(
            @Context HttpServerResponse response,
            @RestPath String jvmId,
            @RestPath long remoteId,
            String body)
            throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        Optional<ActiveRecording> recording =
                recordingHelper.listActiveRecordings(target).stream()
                        .filter(rec -> rec.remoteId == remoteId)
                        .findFirst();
        if (!recording.isPresent()) {
            throw new NotFoundException();
        }
        ActiveRecording activeRecording = recording.get();
        switch (body.strip().toLowerCase()) {
            case "stop":
                if (activeRecording.archiveOnStop) {
                    userAuthorizer.assertAuthorized("archivedrecordings", "write");
                }
                recordingHelper
                        .stopRecording(activeRecording)
                        .await()
                        .atMost(connectionFailedTimeout);
                return null;
            case "save":
                userAuthorizer.assertAuthorized("archivedrecordings", "write");
                ArchiveRequest request =
                        new ArchiveRequest(UUID.randomUUID().toString(), activeRecording);
                logger.tracev(
                        "Request created: ({0}, {1})", request.id(), request.recording().name);
                ResponseDispatch.onComplete(
                        response,
                        () ->
                                bus.publish(
                                        LongRunningRequestGenerator.ARCHIVE_REQUEST_ADDRESS,
                                        request));
                return request.id();
            default:
                throw new BadRequestException(body);
        }
    }

    @POST
    @Transactional
    @Blocking
    @PermissionsAllowed(
            value = {"targets:read", "activerecordings:write"},
            inclusive = true)
    @Operation(
            summary = "Start a new recording on the specified target",
            description =
                    """
                    Create a new Flight Recording on the specified target. The recording will be immediately started
                    and begin capturing Flight Recording data.
                    The recording must be given a name (unique within the
                    target). An event specifier string must be included, which follows the format
                    "template={name},(type={type})". The type parameter is optional and the template name is required.
                    See the Event Templates API for more information about the values that can be used here.
                    """)
    public RestResponse<LinkedRecordingDescriptor> create(
            @Context UriInfo uriInfo,
            @RestPath String jvmId,
            @Parameter(required = true, description = "must be unique within the target") @RestForm
                    String recordingName,
            @Parameter(required = true, description = "ex. template=Profiling,type=TARGET")
                    @RestForm
                    String events,
            @RestForm Optional<String> replace,
            // restart param is deprecated, only 'replace' should be used and takes priority if both
            // are provided
            @Parameter(deprecated = true) @Deprecated @RestForm Optional<Boolean> restart,
            @RestForm Optional<Long> duration,
            @RestForm Optional<Boolean> toDisk,
            @RestForm Optional<Long> maxAge,
            @RestForm Optional<Long> maxSize,
            @RestForm("metadata") Optional<String> rawMetadata,
            @RestForm Optional<Boolean> archiveOnStop,
            @Parameter(
                            description =
                                    "async-profiler events to enable jfrsync mode with (Cryostat"
                                            + " Agent-connected targets only)")
                    @RestForm
                    Optional<List<String>> asprofEvents)
            throws Exception {
        if (StringUtils.isBlank(recordingName)) {
            throw new BadRequestException("\"recordingName\" form parameter must be provided");
        }
        if (StringUtils.isBlank(events)) {
            throw new BadRequestException("\"events\" form parameter must be provided");
        }

        if (archiveOnStop.orElse(false)) {
            userAuthorizer.assertAuthorized("archivedrecordings", "write");
        }

        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();

        Pair<String, TemplateType> pair = recordingHelper.parseEventSpecifier(events);
        Template template =
                recordingHelper.getPreferredTemplate(target, pair.getKey(), pair.getValue());

        Map<String, String> labels = new HashMap<>();
        if (rawMetadata.isPresent()) {
            labels.putAll(mapper.readValue(rawMetadata.get(), Metadata.class).labels);
        }
        RecordingReplace replacement = RecordingReplace.NEVER;
        if (replace.isPresent()) {
            replacement = RecordingReplace.fromString(replace.get());
        } else if (restart.isPresent()) {
            replacement = restart.get() ? RecordingReplace.ALWAYS : RecordingReplace.NEVER;
        }
        ActiveRecording recording =
                recordingHelper
                        .startRecording(
                                target,
                                replacement,
                                template,
                                new RecordingOptions(
                                        recordingName,
                                        toDisk,
                                        archiveOnStop,
                                        duration,
                                        maxSize,
                                        maxAge),
                                labels,
                                asprofEvents.orElse(List.of()))
                        .await()
                        .atMost(Duration.ofSeconds(10));

        return ResponseBuilder.<LinkedRecordingDescriptor>created(
                        uriInfo.getAbsolutePathBuilder().path(String.valueOf(recording.id)).build())
                .entity(recordingHelper.toExternalForm(recording))
                .build();
    }

    @DELETE
    @Transactional
    @Blocking
    @Path("/{remoteId}")
    @PermissionsAllowed(
            value = {"targets:read", "activerecordings:delete"},
            inclusive = true)
    @Operation(
            summary = "Delete a recording from the specified target",
            description =
                    """
                    Delete a recording from the specified target. This will remove it both from Cryostat's database
                    as well as remove the recording and release all resources in the remote target JVM.
                    """)
    public void delete(@RestPath String jvmId, @RestPath long remoteId) throws Exception {
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        var recording = target.getRecordingById(remoteId);
        if (recording == null) {
            throw new NotFoundException();
        }
        recordingHelper.deleteRecording(recording).await().atMost(connectionFailedTimeout);
    }

    @POST
    @Blocking
    @Path("/{remoteId}/upload")
    @PermissionsAllowed(
            value = {"targets:read", "activerecordings:read"},
            inclusive = true)
    @Operation(
            summary = "Upload a recording for analysis in Grafana dashboard",
            description =
                    """
                    Upload the current data stream of the specified recording to the jfr-datasource for online analysis
                    in the associated Grafana dashboard.
                    """)
    @APIResponse(
            responseCode = "200",
            description = "Grafana upload requested; the body is the job ID",
            content =
                    @Content(
                            mediaType = MediaType.TEXT_PLAIN,
                            schema = @Schema(implementation = String.class, format = "uuid")))
    public String uploadToGrafana(
            @Context HttpServerResponse response, @RestPath String jvmId, @RestPath long remoteId)
            throws Exception {
        // Send an intermediate response back to the client while another thread handles the upload
        // request
        logger.trace("Creating grafana upload request");
        GrafanaActiveUploadRequest request =
                new GrafanaActiveUploadRequest(UUID.randomUUID().toString(), remoteId, jvmId);
        logger.tracev(
                "Request created: ({0}, {1}, {2})"
                        + request.id()
                        + request.remoteId()
                        + request.jvmId());
        ResponseDispatch.onComplete(
                response,
                () ->
                        bus.publish(
                                LongRunningRequestGenerator.GRAFANA_ACTIVE_REQUEST_ADDRESS,
                                request));
        return request.id();
    }

    public record LinkedRecordingDescriptor(
            @Schema(required = true) UUID id,
            @Schema(required = true) long remoteId,
            @NotNull RecordingState state,
            @Schema(required = true) long duration,
            @Schema(required = true) long startTime,
            @Schema(required = true) boolean archiveOnStop,
            @Schema(required = true) boolean continuous,
            @Schema(required = true) boolean toDisk,
            @Schema(required = true) long maxSize,
            @Schema(required = true) long maxAge,
            @NotNull String name,
            @NotNull String downloadUrl,
            @NotNull String reportUrl,
            @NotNull Metadata metadata) {
        public LinkedRecordingDescriptor {
            Objects.requireNonNull(state);
            Objects.requireNonNull(name);
            Objects.requireNonNull(downloadUrl);
            Objects.requireNonNull(reportUrl);
            Objects.requireNonNull(metadata);
        }
    }

    @SuppressFBWarnings("EI_EXPOSE_REP")
    public record Metadata(
            @NotNull @Schema(type = SchemaType.ARRAY, implementation = KeyValue.class)
                    Map<String, String> labels)
            implements Serializable {

        private static final long serialVersionUID = 1L;

        public Metadata {
            Objects.requireNonNull(labels);
        }

        public Metadata() {
            this(Map.of());
        }

        public Metadata(Metadata other) {
            this(new HashMap<>((other.labels)));
        }

        public static Metadata empty() {
            return new Metadata(new HashMap<>());
        }
    }

    public static final String ACTIVE_RECORDING_CREATED = "ActiveRecordingCreated";
    public static final String ACTIVE_RECORDING_STOPPED = "ActiveRecordingStopped";
    public static final String ARCHIVED_RECORDING_DELETED = "ArchivedRecordingDeleted";
    public static final String ARCHIVED_RECORDING_CREATED = "ArchivedRecordingCreated";
    public static final String ACTIVE_RECORDING_DELETED = "ActiveRecordingDeleted";
    public static final String ACTIVE_RECORDING_SAVED = "ActiveRecordingSaved";
    public static final String RECORDING_METADATA_UPDATED = "RecordingMetadataUpdated";

    public enum RecordingEventCategory {
        ACTIVE_CREATED(ACTIVE_RECORDING_CREATED),
        ACTIVE_STOPPED(ACTIVE_RECORDING_STOPPED),
        ACTIVE_SAVED(ACTIVE_RECORDING_SAVED),
        ACTIVE_DELETED(ACTIVE_RECORDING_DELETED),
        ARCHIVED_CREATED(ARCHIVED_RECORDING_CREATED),
        ARCHIVED_DELETED(ARCHIVED_RECORDING_DELETED),
        METADATA_UPDATED(RECORDING_METADATA_UPDATED),
        ;

        private final String category;

        private RecordingEventCategory(String category) {
            this.category = category;
        }

        public String category() {
            return category;
        }
    }
}
