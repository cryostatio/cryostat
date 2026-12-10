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
package io.cryostat.rules;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import io.cryostat.ConfigProperties;
import io.cryostat.DeclarativeConfiguration;
import io.cryostat.expressions.MatchExpression;
import io.cryostat.recordings.ActiveRecordings.Metadata;
import io.cryostat.security.rbac.UserAuthorizer;
import io.cryostat.util.EntityExistsException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.security.PermissionsAllowed;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType;
import org.eclipse.microprofile.openapi.annotations.headers.Header;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestPath;
import org.jboss.resteasy.reactive.RestResponse;
import org.jboss.resteasy.reactive.RestResponse.ResponseBuilder;

@Path("/api/v5/rules")
public class Rules {

    @ConfigProperty(name = ConfigProperties.RULES_DIR)
    java.nio.file.Path dir;

    @Inject DeclarativeConfiguration declarativeConfiguration;
    @Inject EventBus bus;
    @Inject ObjectMapper mapper;
    @Inject UserAuthorizer userAuthorizer;
    @Inject Logger logger;

    @Transactional
    void onStart(@Observes StartupEvent evt) {
        try {
            declarativeConfiguration
                    .walk(dir)
                    .forEach(
                            path -> {
                                try (var is = new BufferedInputStream(Files.newInputStream(path))) {
                                    var declarativeRule = mapper.readValue(is, Rule.class);
                                    logger.tracev(
                                            "Processing declarative Automated Rule with name"
                                                    + " \"{0}\" at {1}",
                                            declarativeRule.name, path);
                                    var exists =
                                            Rule.find("name", declarativeRule.name).count() != 0;
                                    if (exists) {
                                        logger.tracev(
                                                "Rule with name \"{0}\" already exists in database."
                                                        + " Skipping declarative rule at {1}",
                                                declarativeRule.name, path);
                                        return;
                                    }
                                    declarativeRule.persistAndFlush();
                                } catch (IOException ioe) {
                                    logger.warn(ioe);
                                } catch (Exception e) {
                                    logger.error(e);
                                }
                            });
        } catch (IOException e) {
            logger.error(e);
        }
    }

    @GET
    @PermissionsAllowed(value = "automatedrules:read", inclusive = true)
    @Operation(summary = "List all Automated Rules")
    public List<Rule> list() {
        return Rule.listAll();
    }

    @GET
    @PermissionsAllowed(value = "automatedrules:read", inclusive = true)
    @Path("/{id}")
    @Operation(summary = "Get an Automated Rule by id")
    public Rule get(@RestPath UUID id) {
        return Rule.find("id", id).singleResult();
    }

    @Transactional
    @POST
    @PermissionsAllowed(
            value = {"automatedrules:write", "matchexpressions:write"},
            inclusive = true)
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(summary = "Create a new Automated Rule")
    @RequestBody(
            content =
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(implementation = RuleRequest.class)))
    @APIResponse(
            responseCode = "201",
            description = "The Automated Rule was created",
            headers =
                    @Header(
                            name = "Location",
                            description = "URI of the newly created Automated Rule",
                            schema = @Schema(type = SchemaType.STRING, format = "uri")),
            content =
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(implementation = Rule.class)))
    public RestResponse<Rule> create(@Context UriInfo uriInfo, Rule rule) {
        // TODO validate the incoming rule
        if (rule == null) {
            throw new BadRequestException("POST body was null");
        }
        if (Rule.find("name", rule.name).count() > 0) {
            throw new EntityExistsException("Rule", rule.name);
        }
        if (rule.preservedArchives > 0) {
            userAuthorizer.assertAuthorized("archivedrecordings", "delete");
        }
        if (rule.description == null) {
            rule.description = "";
        }
        rule.persist();

        return ResponseBuilder.<Rule>created(
                        uriInfo.getAbsolutePathBuilder().path(rule.id.toString()).build())
                .entity(rule)
                .build();
    }

    @Transactional
    @PATCH
    @PermissionsAllowed(
            value = {"automatedrules:write", "matchexpressions:write"},
            inclusive = true)
    @Path("/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Operation(
            summary = "Update an Automated Rule",
            description =
                    """
                    Update Automated Rule parameters, such as whether the rule is currently active or not.
                    """)
    @RequestBody(
            content =
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(implementation = RuleUpdateRequest.class)))
    public Rule update(
            @RestPath UUID id,
            @QueryParam("clean") @DefaultValue("false") boolean clean,
            JsonObject body) {
        Rule rule = Rule.find("id", id).singleResult();
        if (rule == null) {
            throw new NotFoundException("Rule with id " + id + " not found");
        }

        if (body.containsKey("name") && !Objects.equals(body.getString("name"), rule.name)) {
            throw new BadRequestException("Rule name cannot be updated");
        }

        if (body.containsKey("preservedArchives")) {
            rule.preservedArchives = body.getInteger("preservedArchives");
        }
        if (rule.preservedArchives > 0) {
            userAuthorizer.assertAuthorized("archivedrecordings", "delete");
        }

        // order matters here, we want to clean before we disable
        if (body.containsKey("enabled") && !body.getBoolean("enabled") && clean) {
            bus.send(Rule.RULE_ADDRESS + "?clean", rule);
        }
        if (body.containsKey("enabled")) {
            rule.enabled = body.getBoolean("enabled");
        }
        if (body.containsKey("matchExpression")) {
            String bodyExpr = body.getString("matchExpression");
            if (!Objects.equals(rule.matchExpression.script, bodyExpr)) {
                MatchExpression expr = new MatchExpression(bodyExpr);
                expr.persist();
                rule.matchExpression = expr;
            }
        }
        if (body.containsKey("description")) {
            rule.description = body.getString("description");
        }
        if (body.containsKey("eventSpecifier")) {
            rule.eventSpecifier = body.getString("eventSpecifier");
        }
        if (body.containsKey("archivalPeriodSeconds")) {
            rule.archivalPeriodSeconds = body.getInteger("archivalPeriodSeconds");
        }
        if (body.containsKey("initialDelaySeconds")) {
            rule.initialDelaySeconds = body.getInteger("initialDelaySeconds");
        }
        if (body.containsKey("maxAgeSeconds")) {
            rule.maxAgeSeconds = body.getInteger("maxAgeSeconds");
        }
        if (body.containsKey("maxSizeBytes")) {
            rule.maxSizeBytes = body.getInteger("maxSizeBytes");
        }
        if (body.containsKey("metadata")) {
            rule.metadata = body.getJsonObject("metadata").mapTo(Metadata.class);
        }

        rule.persist();

        return rule;
    }

    @Transactional
    @POST
    @PermissionsAllowed(
            value = {"automatedrules:write", "matchexpressions:write"},
            inclusive = true)
    @Consumes({MediaType.MULTIPART_FORM_DATA, MediaType.APPLICATION_FORM_URLENCODED})
    @APIResponse(
            responseCode = "201",
            description = "The Automated Rule was created",
            headers =
                    @Header(
                            name = "Location",
                            description = "URI of the newly created Automated Rule",
                            schema = @Schema(type = SchemaType.STRING, format = "uri")),
            content =
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(implementation = Rule.class)))
    public RestResponse<Rule> create(
            @Context UriInfo uriInfo,
            @RestForm String name,
            @RestForm String description,
            @RestForm String matchExpression,
            @RestForm String eventSpecifier,
            @RestForm int archivalPeriodSeconds,
            @RestForm int initialDelaySeconds,
            @RestForm int preservedArchives,
            @RestForm int maxAgeSeconds,
            @RestForm int maxSizeBytes,
            @RestForm("metadata") Optional<String> rawMetadata,
            @RestForm boolean enabled)
            throws JsonMappingException, JsonProcessingException {
        MatchExpression expr = new MatchExpression(matchExpression);
        expr.persist();
        Rule rule = new Rule();
        rule.name = name;
        rule.description = description;
        rule.matchExpression = expr;
        rule.eventSpecifier = eventSpecifier;
        rule.archivalPeriodSeconds = archivalPeriodSeconds;
        rule.initialDelaySeconds = initialDelaySeconds;
        rule.preservedArchives = preservedArchives;
        rule.maxAgeSeconds = maxAgeSeconds;
        rule.maxSizeBytes = maxSizeBytes;
        if (rawMetadata.isPresent()) {
            rule.metadata = mapper.readValue(rawMetadata.get(), Metadata.class);
        }
        rule.enabled = enabled;

        if (rule.preservedArchives > 0) {
            userAuthorizer.assertAuthorized("archivedrecordings", "delete");
        }

        rule.persist();

        return ResponseBuilder.<Rule>created(
                        uriInfo.getAbsolutePathBuilder().path(rule.id.toString()).build())
                .entity(rule)
                .build();
    }

    @Transactional
    @DELETE
    @PermissionsAllowed(
            value = {"automatedrules:delete", "matchexpressions:delete"},
            inclusive = true)
    @Path("/{id}")
    @Operation(summary = "Delete an Automated Rule")
    public void delete(
            @RestPath UUID id, @QueryParam("clean") @DefaultValue("false") boolean clean) {
        Rule rule = Rule.find("id", id).singleResult();
        if (rule == null) {
            throw new NotFoundException("Rule with id " + id + " not found");
        }
        if (clean) {
            bus.send(Rule.RULE_ADDRESS + "?clean", rule);
        }
        rule.delete();
    }

    /*
     * The records below exist only to describe the JSON request body in the generated OpenAPI
     * document. Responses render Metadata's labels as an array of KeyValue objects, but
     * deserialization is untouched by ObjectMapperCustomization and still expects the plain JSON
     * object form, so the request schema cannot reuse Rule directly. Keep them in sync with Rule.
     */

    @Schema(
            name = "MetadataRequest",
            description = "Recording metadata as accepted in request bodies",
            requiredProperties = {"labels"})
    record MetadataRequest(Map<String, String> labels) {}

    /**
     * The {@code update} endpoint reads its body as a raw {@link JsonObject}, which the OpenAPI
     * scanner would otherwise render as an array of map entries. Every property is optional: only
     * the keys actually present are applied. {@code name} may be sent but must match the existing
     * rule, as rules cannot be renamed.
     */
    @Schema(
            name = "RuleUpdateRequest",
            description = "A partial update to an existing Automated Rule")
    record RuleUpdateRequest(
            @Schema(pattern = "\\S") String name,
            String description,
            MatchExpression matchExpression,
            @Schema(pattern = "\\S") String eventSpecifier,
            @Schema(minimum = "0") Integer archivalPeriodSeconds,
            @Schema(minimum = "0") Integer initialDelaySeconds,
            @Schema(minimum = "0") Integer preservedArchives,
            @Schema(minimum = "-1") Integer maxAgeSeconds,
            @Schema(minimum = "-1") Integer maxSizeBytes,
            MetadataRequest metadata,
            Boolean enabled) {}

    @Schema(
            name = "RuleRequest",
            description = "An Automated Rule as accepted in request bodies",
            requiredProperties = {
                "name",
                "description",
                "matchExpression",
                "eventSpecifier",
                "metadata"
            })
    record RuleRequest(
            Long id,
            @Schema(pattern = "\\S") String name,
            String description,
            MatchExpression matchExpression,
            @Schema(pattern = "\\S") String eventSpecifier,
            @Schema(minimum = "0") int archivalPeriodSeconds,
            @Schema(minimum = "0") int initialDelaySeconds,
            @Schema(minimum = "0") int preservedArchives,
            @Schema(minimum = "-1") int maxAgeSeconds,
            @Schema(minimum = "-1") int maxSizeBytes,
            MetadataRequest metadata,
            boolean enabled) {}
}
