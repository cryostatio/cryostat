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
package io.cryostat.credentials;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import io.cryostat.ConfigProperties;
import io.cryostat.DeclarativeConfiguration;
import io.cryostat.expressions.MatchExpression;
import io.cryostat.expressions.MatchExpression.TargetMatcher;
import io.cryostat.targets.Target;
import io.cryostat.targets.TargetConnectionManager;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.security.PermissionsAllowed;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.faulttolerance.api.RateLimit;
import io.smallrye.mutiny.Uni;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.PersistenceException;
import jakarta.transaction.Transactional;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.faulttolerance.Bulkhead;
import org.eclipse.microprofile.faulttolerance.Retry;
import org.eclipse.microprofile.faulttolerance.Timeout;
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
import org.projectnessie.cel.tools.ScriptException;

@Path("/api/v5/credentials")
public class Credentials {

    @ConfigProperty(name = ConfigProperties.CREDENTIALS_DIR)
    java.nio.file.Path dir;

    @Inject DeclarativeConfiguration declarativeConfiguration;
    @Inject TargetConnectionManager connectionManager;
    @Inject TargetMatcher targetMatcher;
    @Inject ObjectMapper mapper;
    @Inject Logger logger;

    @Transactional
    void onStart(@Observes StartupEvent evt) {
        try {
            declarativeConfiguration
                    .walk(dir)
                    .forEach(
                            path -> {
                                logger.tracev("Creating credential from path: {0}", path);
                                try (var is = new BufferedInputStream(Files.newInputStream(path))) {
                                    var credential = mapper.readValue(is, Credential.class);
                                    // FIXME: Persisting the matchExpression here will allow
                                    // duplicates since the matchExpression gets a new ID. If the
                                    // data model gets reworked to deduplicate we'll need to add
                                    // application logic here to link it to the existing match
                                    // expression.
                                    credential.persistAndFlush();
                                } catch (Exception e) {
                                    logger.error("Failed to create credentials from file", e);
                                }
                            });
        } catch (IOException e) {
            logger.error(e);
        }
    }

    @POST
    @Blocking
    @PermissionsAllowed(
            value = {"targets:read", "credentials:read"},
            inclusive = true)
    @Path("/test/{targetId}")
    @Operation(
            summary =
                    "Test if the supplied username/password are valid credentials for the specified"
                            + " target.")
    public Uni<CredentialTestResult> checkCredentialForTarget(
            @RestPath UUID targetId, @RestForm String username, @RestForm String password)
            throws URISyntaxException {
        Target target = Target.getTargetById(targetId);
        return connectionManager
                .executeDirect(
                        target,
                        Optional.empty(),
                        (conn) -> {
                            conn.connect();
                            return CredentialTestResult.NA;
                        })
                .onFailure()
                .recoverWithUni(
                        () -> {
                            Credential cred = new Credential();
                            cred.username = username;
                            cred.password = password;
                            return connectionManager
                                    .executeDirect(
                                            target,
                                            Optional.of(cred),
                                            (conn) -> {
                                                conn.connect();
                                                return CredentialTestResult.SUCCESS;
                                            })
                                    .onFailure(
                                            t ->
                                                    connectionManager.isJmxAuthFailure(t)
                                                            || connectionManager.isAgentAuthFailure(
                                                                    t))
                                    .recoverWithItem(t -> CredentialTestResult.FAILURE);
                        });
    }

    @Blocking
    @Bulkhead
    @GET
    @PermissionsAllowed(
            value = {"targets:read", "credentials:read"},
            inclusive = true)
    @Operation(
            summary = "List information about all of the available Stored Credentials.",
            description =
                    """
                    Returns a list of match results. A match result includes the Stored Credential's ID,
                    its Match Expression, and a list of currently discovered Targets which match that expression
                    and are therefore candidates for Cryostat to select this Credential.
                    """)
    public List<CredentialMatchResult> list() {
        return QuarkusTransaction.joiningExisting()
                .call(() -> Credential.<Credential>listAll())
                .parallelStream()
                .map(
                        c -> {
                            try {
                                return safeResult(
                                        QuarkusTransaction.joiningExisting()
                                                .call(() -> Credential.findById(c.id)),
                                        targetMatcher);
                            } catch (ScriptException e) {
                                logger.warn(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    @Blocking
    @Bulkhead
    @GET
    @PermissionsAllowed(
            value = {"targets:read", "credentials:read"},
            inclusive = true)
    @Path("/{id}")
    @Operation(
            summary = "Get information about a Stored Credential",
            description =
                    """
                    Get match result information about a specific Stored Credential. A match result includes the Stored
                    Credential's ID, its Match Expression, and a list of currently discovered Targets which match that
                    expression and are therefore candidates for Cryostat to select this Credential.
                    """)
    public CredentialMatchResult get(@RestPath UUID id) {
        try {
            Credential credential = Credential.find("id", id).singleResult();
            return safeResult(credential, targetMatcher);
        } catch (ScriptException e) {
            logger.error("Error retrieving credential", e);
            throw new InternalServerErrorException(e);
        }
    }

    @Transactional
    @Bulkhead
    @Timeout
    @Retry(retryOn = {SQLException.class, PersistenceException.class})
    @RateLimit
    @Blocking
    @POST
    @PermissionsAllowed(value = "credentials:write", inclusive = true)
    @Operation(
            summary = "Define a new Stored Credential",
            description =
                    """
                    Define a new Stored Credential. Requires a match expression which defines which targets require
                    this credential, and the username and password to use to pass authentication checks on those
                    targets. Stored Credentials are stored in an encrypted keyring using symmetric encryption and an
                    encryption key configured on the Cryostat database.
                    """)
    @APIResponse(
            responseCode = "201",
            description = "The Stored Credential was created",
            headers =
                    @Header(
                            name = "Location",
                            description = "URI of the newly created Stored Credential",
                            schema = @Schema(type = SchemaType.STRING, format = "uri")),
            content =
                    @Content(
                            mediaType = MediaType.APPLICATION_JSON,
                            schema = @Schema(implementation = Credential.class)))
    public RestResponse<Credential> create(
            @Context UriInfo uriInfo,
            @RestForm String matchExpression,
            @RestForm String username,
            @RestForm String password) {
        MatchExpression expr = new MatchExpression(matchExpression);
        expr.persist();
        Credential credential = new Credential();
        credential.matchExpression = expr;
        credential.username = username;
        credential.password = password;
        credential.persist();
        return ResponseBuilder.<Credential>created(
                        uriInfo.getAbsolutePathBuilder().path(credential.id.toString()).build())
                .entity(credential)
                .build();
    }

    @Bulkhead
    @Timeout
    @RateLimit
    @POST
    @Blocking
    @PermissionsAllowed(
            value = {"credentials:read", "matchexpressions:read"},
            inclusive = true)
    @Consumes({MediaType.MULTIPART_FORM_DATA, MediaType.APPLICATION_FORM_URLENCODED})
    @Path("/check-exists")
    @Operation(
            summary =
                    """
                    Check if a Credential already exists with an identical MatchExpression
                            script.
                    """)
    public RestResponse<Credential> checkCredentialExists(@RestForm String script) {
        var result = Credential.find("matchExpression.script", script);
        if (result.count() == 0) {
            return RestResponse.notFound();
        }
        return RestResponse.ok(result.firstResult());
    }

    @Transactional
    @Bulkhead
    @Timeout
    @RateLimit
    @Blocking
    @DELETE
    @PermissionsAllowed(value = "credentials:delete", inclusive = true)
    @Path("/{id}")
    @Operation(summary = "Delete a Stored Credential")
    public void delete(@RestPath UUID id) {
        Credential.find("id", id).singleResult().delete();
    }

    static CredentialMatchResult notificationResult(Credential credential) throws ScriptException {
        // TODO populating this on the credential post-persist hook leads to a database validation
        // error because the expression ends up getting defined twice with the same ID, somehow.
        // Populating this field with 0 means the UI is inaccurate when a new credential is first
        // defined, but after a refresh the data correctly updates.
        return new CredentialMatchResult(credential, List.of());
    }

    static CredentialMatchResult safeResult(Credential credential, TargetMatcher matcher)
            throws ScriptException {
        var matchedTargets = matcher.match(credential.matchExpression).targets();
        return new CredentialMatchResult(credential, matchedTargets);
    }

    static record CredentialMatchResult(
            @Schema(required = true) UUID id,
            @NotNull MatchExpression matchExpression,
            @NotNull Collection<Target> targets) {
        CredentialMatchResult(Credential credential, Collection<Target> targets) {
            this(credential.id, credential.matchExpression, new ArrayList<>(targets));
        }
    }

    static enum CredentialTestResult {
        SUCCESS,
        FAILURE,
        NA;
    }
}
