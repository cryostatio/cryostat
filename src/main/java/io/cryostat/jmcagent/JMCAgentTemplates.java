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
package io.cryostat.jmcagent;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Objects;

import io.cryostat.core.jmcagent.ProbeTemplate;
import io.cryostat.libcryostat.sys.FileSystem;

import io.quarkus.security.PermissionsAllowed;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType;
import org.eclipse.microprofile.openapi.annotations.headers.Header;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestResponse;
import org.jboss.resteasy.reactive.RestResponse.ResponseBuilder;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import org.xml.sax.SAXException;

@Path("/api/v5/jmc-agent/probe-templates")
public class JMCAgentTemplates {

    @Inject Logger logger;
    @Inject S3ProbeTemplateService service;
    @Inject FileSystem fs;

    @Blocking
    @GET
    @PermissionsAllowed(value = "jmcagent:read", inclusive = true)
    @Operation(summary = "List defined probe templates")
    public List<ProbeTemplateResponse> getProbeTemplates() {
        return service.getTemplates().stream()
                .map(SerializableProbeTemplateInfo::fromProbeTemplate)
                .map(ProbeTemplateResponse::new)
                .toList();
    }

    @Blocking
    @GET
    @PermissionsAllowed(value = "jmcagent:read", inclusive = true)
    @Path("/{probeTemplateName}")
    @Produces(MediaType.APPLICATION_XML)
    @Operation(summary = "Get a specific probe template")
    public String getProbeTemplate(@RestPath String probeTemplateName)
            throws IOException, SAXException {
        return service.getTemplateContent(probeTemplateName);
    }

    @Blocking
    @DELETE
    @PermissionsAllowed(value = "jmcagent:delete", inclusive = true)
    @Path("/{probeTemplateName}")
    @Operation(summary = "Delete the specified probe template")
    public void deleteProbeTemplate(@RestPath String probeTemplateName) {
        service.deleteTemplate(probeTemplateName);
    }

    @Blocking
    @POST
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @PermissionsAllowed(value = "jmcagent:write", inclusive = true)
    @Operation(
            summary = "Create a probe template",
            description =
                    """
                        Create a probe template. This requires a probe template file upload in XML format. See
                        https://github.com/openjdk/jmc/blob/master/agent/README.md and
                        https://github.com/openjdk/jmc/blob/master/agent/src/main/resources/org/openjdk/jmc/agent/impl/jfrprobes_schema.xsd
                        for more information about this file format.
                    """)
    @APIResponse(
            responseCode = "201",
            description = "The probe template was created",
            headers =
                    @Header(
                            name = "Location",
                            description = "URI of the newly created probe template",
                            schema = @Schema(type = SchemaType.STRING, format = "uri")),
            content =
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(implementation = ProbeTemplate.class)))
    @APIResponse(responseCode = "400", description = "Bad Request")
    public RestResponse<ProbeTemplate> uploadProbeTemplate(
            @Context UriInfo uriInfo,
            @RestForm("probeTemplate") FileUpload body,
            @RestForm("name") String name)
            throws IOException, SAXException {
        if (body == null || body.filePath() == null || !"probeTemplate".equals(body.name())) {
            throw new BadRequestException("Request must contain a 'probeTemplate' file upload");
        }
        try {
            if (StringUtils.isBlank(name)) {
                throw new BadRequestException("Request must contain a 'name' form parameter");
            }
            var probeTemplate = service.addTemplate(body.filePath(), name);
            return ResponseBuilder.<ProbeTemplate>created(
                            uriInfo.getAbsolutePathBuilder()
                                    .path(probeTemplate.getFileName())
                                    .build())
                    .entity(probeTemplate)
                    .build();
        } finally {
            // Clean up the uploaded file, whether processing succeeded or failed,
            // to avoid leaking temporary files.
            try {
                Files.delete(body.filePath());
            } catch (IOException ioe) {
                logger.warn(ioe);
            }
        }
    }

    static record ProbeTemplateResponse(@NotNull String name, @NotNull String xml) {
        ProbeTemplateResponse {
            Objects.requireNonNull(name);
            Objects.requireNonNull(xml);
        }

        ProbeTemplateResponse(SerializableProbeTemplateInfo templateInfo) {
            this(templateInfo.name(), templateInfo.xml());
        }
    }
}
