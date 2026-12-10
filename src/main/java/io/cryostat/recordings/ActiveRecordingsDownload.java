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
import java.util.UUID;

import io.cryostat.Producers;
import io.cryostat.security.rbac.SecurityContextResolver;
import io.cryostat.security.rbac.SsarAuthorizer;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.util.HttpMimeType;

import io.quarkus.security.PermissionsAllowed;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.common.annotation.Identifier;
import io.vertx.ext.web.RoutingContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.HttpHeaders;
import org.apache.commons.codec.binary.Base64;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestResponse;
import org.jboss.resteasy.reactive.RestResponse.ResponseBuilder;

@Path("/api/v5/active-download/{id}")
public class ActiveRecordingsDownload {

    @Inject RecordingHelper recordingHelper;
    @Inject SecurityContextResolver securityContextResolver;
    @Inject UserAuthorizer userAuthorizer;
    @Inject RoutingContext routingContext;
    @Inject Logger logger;

    @Inject
    @Identifier(Producers.BASE64_URL)
    Base64 base64Url;

    @GET
    @Blocking
    @PermissionsAllowed(value = "activerecordings:read", inclusive = true)
    @Operation(
            summary = "Download a Flight Recording binary file",
            description =
                    """
                    Given a recording ID and a remote recording ID within that target, Cryostat will open a remote
                    connection to the target and pipe back a data stream containing the Flight Recording binary file
                    format for that recording. The client can feed this data to other tooling which ingests the JFR
                    binary file format.
                    """)
    public RestResponse<InputStream> handleActiveDownload(@RestPath UUID id) throws Exception {
        ActiveRecording recording = ActiveRecording.find("id", id).singleResult();
        String rawToken = (String) routingContext.get(SsarAuthorizer.ATTR_RAW_ACCESS_TOKEN);
        String namespace = securityContextResolver.resolveNamespace(recording.target.jvmId);
        userAuthorizer.assertAuthorized("activerecordings", "read", namespace, rawToken);
        return ResponseBuilder.<InputStream>ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        String.format("attachment; filename=\"%s.jfr\"", recording.name))
                .header(HttpHeaders.CONTENT_TYPE, HttpMimeType.OCTET_STREAM.mime())
                .entity(recordingHelper.getActiveInputStream(recording))
                .build();
    }
}
