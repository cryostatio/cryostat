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

package io.cryostat.triggers;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.cryostat.ConfigProperties;
import io.cryostat.libcryostat.triggers.SmartTrigger;
import io.cryostat.security.rbac.TargetScoped;
import io.cryostat.targets.Target;
import io.cryostat.targets.TargetConnectionManager;
import io.cryostat.targets.TargetUpdateService;
import io.cryostat.ws.MessagingServer;
import io.cryostat.ws.Notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.quarkus.security.PermissionsAllowed;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestPath;

@Path("/api/v5/targets/{jvmId}/smart-triggers")
public class SmartTriggers {

    @Inject Logger log;

    @Inject TargetConnectionManager targetConnectionManager;

    @ConfigProperty(name = ConfigProperties.CONNECTIONS_UPLOAD_TIMEOUT)
    Duration uploadFailedTimeout;

    static final String SMART_TRIGGER_CREATED = "TriggerCreated";
    static final String SMART_TRIGGER_DELETED = "TriggerDeleted";
    public static final String SMART_TRIGGER_SYNC = "TriggerSync";

    @Inject EventBus bus;

    @Inject ObjectMapper mapper;

    @PermissionsAllowed(
            value = {"targets:read", "smarttriggers:read"},
            inclusive = true)
    @TargetScoped(permissions = {"smarttriggers:read"})
    @Transactional
    @Produces({MediaType.APPLICATION_JSON})
    @GET
    @Operation(summary = "Retrieve all currently active Smart Triggers for a target")
    public List<SmartTrigger> getSmartTriggers(@RestPath String jvmId) {
        log.trace("Smart triggers list request received");
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        if (!target.isAgent()) {
            throw new BadRequestException("Smart Triggers are unsupported for non-agent targets");
        }
        return targetConnectionManager.executeConnectedTask(
                target,
                conn -> {
                    return conn.listSmartTriggers();
                },
                uploadFailedTimeout);
    }

    @PermissionsAllowed(
            value = {"targets:read", "smarttriggers:write"},
            inclusive = true)
    @TargetScoped(permissions = {"smarttriggers:write"})
    @Transactional
    @POST
    @Operation(
            summary = "Define a new Smart Trigger for a target",
            description =
                    """
                    Define a new Smart Trigger. A custom trigger definition must consist of both an expression
                    that defines the overall trigger condition and the name of an event template that is used
                    for the JFR Recording. The entire trigger expression must be enclosed in square brackets,
                    with the recording template name specified after a ~. For an example definition:
                    [ProcessCpuLoad > 0.2 ; TargetDuration > duration(\"30s\")]~profile
                    """)
    public void addSmartTriggers(@RestPath String jvmId, @RestForm String definition) {
        log.tracev("Smart Triggers Add request received: {0}", definition);
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        if (!target.isAgent()) {
            throw new BadRequestException("Smart Triggers are unsupported for non-agent targets");
        }
        targetConnectionManager.executeConnectedTask(
                target,
                conn -> {
                    conn.enableSmartTriggers(definition);
                    return null;
                },
                uploadFailedTimeout);
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(
                        SMART_TRIGGER_CREATED,
                        Map.of("trigger", definition, "jvmId", target.jvmId)));
    }

    @Path("/{id}")
    @PermissionsAllowed(
            value = {"targets:read", "smarttriggers:delete"},
            inclusive = true)
    @TargetScoped(permissions = {"smarttriggers:delete"})
    @Transactional
    @DELETE
    @Operation(
            summary = "Delete a currently active Smart Trigger for a target",
            description =
                    """
                    Delete an active Smart Trigger. A custom trigger definition must consist of both an expression
                    that defines the overall trigger condition and the name of an event template that is used
                    for the JFR Recording. The entire trigger expression must be enclosed in square brackets,
                    with the recording template name specified after a ~. For an example definition:
                    [ProcessCpuLoad > 0.2 ; TargetDuration > duration(\"30s\")]~profile
                    """)
    public void removeSmartTriggers(@RestPath String jvmId, @RestPath String id) {
        log.tracev("Smart Triggers Remove request received: {0}", id);
        Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
        if (!target.isAgent()) {
            throw new BadRequestException("Smart Triggers are unsupported for non-agent targets");
        }
        targetConnectionManager.executeConnectedTask(
                target,
                conn -> {
                    conn.disableSmartTrigger(id);
                    return null;
                },
                uploadFailedTimeout);
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(
                        SMART_TRIGGER_DELETED, Map.of("trigger", id, "jvmId", target.jvmId)));
    }

    @Path("/sync")
    @PermissionsAllowed(
            value = {"targets:read", "activerecordings:read", "activerecordings:write"},
            inclusive = true)
    @TargetScoped(permissions = {"activerecordings:write"})
    @Transactional
    @POST
    public void syncRecordings(@RestPath String jvmId, String body) {
        try {
            log.tracev("Smart Trigger Sync request received {}", body);
            Target target = Target.getTargetByJvmId(jvmId).orElseThrow();
            bus.publish(TargetUpdateService.class.getName(), target);
            List<String> removedIds =
                    mapper.readValue(body, SmartTriggerUpdate.class).removedTriggers;
            // Trigger has concluded, fire deletion notification
            for (String id : removedIds) {
                bus.publish(
                        MessagingServer.class.getName(),
                        new Notification(
                                SMART_TRIGGER_DELETED,
                                Map.of("trigger", id, "jvmId", target.jvmId)));
            }
        } catch (Exception e) {
            log.warn("Error while parsing smart trigger request: ", e);
        }
    }

    @SuppressFBWarnings("EI_EXPOSE_REP")
    public record SmartTriggerUpdate(
            List<String> addedTriggers,
            List<String> removedTriggers,
            List<String> updatedTriggers) {}
    ;
}
