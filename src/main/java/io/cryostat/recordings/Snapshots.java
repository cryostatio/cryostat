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

import java.time.Duration;

import io.cryostat.ConfigProperties;
import io.cryostat.recordings.ActiveRecordings.LinkedRecordingDescriptor;
import io.cryostat.recordings.RecordingHelper.SnapshotCreationException;
import io.cryostat.security.rbac.TargetScoped;
import io.cryostat.targets.Target;

import io.quarkus.security.PermissionsAllowed;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestResponse;
import org.jboss.resteasy.reactive.RestResponse.ResponseBuilder;

@Path("/api/v5/targets/{jvmId}/recordings/snapshot")
public class Snapshots {

    @Inject RecordingHelper recordingHelper;
    @Inject Logger logger;

    @ConfigProperty(name = ConfigProperties.CONNECTIONS_FAILED_TIMEOUT)
    Duration connectionFailedTimeout;

    @POST
    @Blocking
    @Transactional
    @PermissionsAllowed(
            value = {"targets:read", "activerecordings:write"},
            inclusive = true)
    @TargetScoped(permissions = {"activerecordings:write"})
    @Operation(summary = "Create a JFR Snapshot on the specified target")
    public RestResponse<LinkedRecordingDescriptor> createSnapshot(@RestPath String jvmId)
            throws Exception {
        return recordingHelper
                .createSnapshot(Target.getTargetByJvmId(jvmId).orElseThrow())
                .onItem()
                .transform(
                        recording ->
                                ResponseBuilder.ok(recordingHelper.toExternalForm(recording))
                                        .build())
                .onFailure(SnapshotCreationException.class)
                .recoverWithItem(ResponseBuilder.<LinkedRecordingDescriptor>accepted().build())
                .await()
                .atMost(connectionFailedTimeout);
    }
}
