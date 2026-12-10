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
package io.cryostat;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.nullValue;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import io.cryostat.util.HttpStatusCodeIdentifier;
import io.cryostat.util.WebSocketTestClient;

import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import jakarta.websocket.DeploymentException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;

public abstract class AbstractTestBase {

    public static final String SELF_JMX_URL = "service:jmx:rmi:///jndi/rmi://localhost:0/jmxrmi";
    public static final String SELFTEST_ALIAS = "selftest";

    public static final String TEMPLATE_CONTINUOUS = "template=Continuous";

    @TestHTTPResource("/api/notifications")
    URI wsUri;

    @TestHTTPResource("/")
    protected URL baseUrl;

    @ConfigProperty(name = "storage.buckets.archives.name")
    String archivesBucket;

    @ConfigProperty(name = "test.storage.enabled", defaultValue = "false")
    boolean storageEnabled;

    @ConfigProperty(name = "test.storage.timeout", defaultValue = "5m")
    Duration storageTimeout;

    @ConfigProperty(name = "test.storage.retry", defaultValue = "5s")
    Duration storageRetry;

    @Inject S3Client storage;
    @Inject Logger logger;
    @Inject protected Scheduler scheduler;

    protected int selfId = -1;
    protected String selfJvmId = "";
    protected int selfRecordingId = -1;

    protected static WebSocketTestClient webSocketClient;

    @BeforeEach
    void setupTestBase()
            throws InterruptedException,
                    SchedulerException,
                    IOException,
                    DeploymentException,
                    TimeoutException {
        if (webSocketClient == null) {
            webSocketClient = new WebSocketTestClient(wsUri);
        }
        if (!webSocketClient.isConnected()) {
            webSocketClient.connect();
        }
        webSocketClient.clearMessages();

        cleanupSelfActiveAndArchivedRecordings();

        restartScheduler();

        if (!storageEnabled) {
            return;
        }

        long totalTime = 0;
        while (!bucketExists(archivesBucket)) {
            long start = System.nanoTime();
            Thread.sleep(storageRetry.toMillis());
            long elapsed = System.nanoTime() - start;
            totalTime += elapsed;
            if (Duration.ofNanos(totalTime).compareTo(storageTimeout) > 0) {
                throw new IllegalStateException("Storage took too long to become ready");
            }
        }
    }

    @AfterEach
    void cleanupTestBase() throws SchedulerException, IOException {
        cleanupSelfActiveAndArchivedRecordings();
        shutdownScheduler();

        if (webSocketClient != null) {
            webSocketClient.clearMessages();
        }
    }

    @AfterAll
    static void tearDownWebSocketClient() throws IOException {
        if (webSocketClient != null) {
            webSocketClient.disconnect();
        }
    }

    protected void shutdownScheduler() throws SchedulerException {
        if (scheduler.isStarted() && !scheduler.isInStandbyMode()) {
            scheduler.standby();
        }

        // Wait for currently executing jobs to complete before clearing
        int maxWaitMs = 10000;
        int waitedMs = 0;
        int pollIntervalMs = 100;
        while (!scheduler.getCurrentlyExecutingJobs().isEmpty() && waitedMs < maxWaitMs) {
            try {
                long start = System.nanoTime();
                Thread.sleep(pollIntervalMs);
                long end = System.nanoTime();
                long elapsed = Duration.ofNanos(end).minus(Duration.ofNanos(start)).toMillis();
                waitedMs += elapsed;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.warn("Interrupted while waiting for scheduler jobs to complete");
                break;
            }
        }

        if (!scheduler.getCurrentlyExecutingJobs().isEmpty()) {
            logger.warnv(
                    "Scheduler still has {0} executing jobs after {1}ms wait, forcing clear",
                    scheduler.getCurrentlyExecutingJobs().size(), waitedMs);
        }

        scheduler.clear();
    }

    protected void restartScheduler() throws SchedulerException {
        if (!scheduler.isStarted() || scheduler.isInStandbyMode()) {
            scheduler.start();
        }
    }

    public String cleanupQuery() {
        return cleanupQuery(storageEnabled);
    }

    public static String cleanupQuery(boolean storageEnabled) {
        String query =
                """
                query TestCleanup($targetIds: [ BigInteger! ]) {
                  targetNodes(filter: { targetIds: $targetIds }) {
                    descendantTargets {
                      target {
                        recordings {
                          active {
                            data {
                              doDelete {
                                name
                              }
                            }
                          }
                          %s
                        }
                        %s
                      }
                    }
                  }
                }
                """;
        String diagnosticsFragment =
                """
                    threadDumps {
                      data {
                        doDelete {
                          threadDumpId
                        }
                      }
                    }
                    heapDumps {
                      data {
                        doDelete {
                          heapDumpId
                        }
                      }
                    }
                """;
        String archivesFragment =
                """
                archived {
                  data {
                    doDelete {
                      name
                    }
                  }
                }
                """;
        return String.format(
                query,
                storageEnabled ? diagnosticsFragment : "",
                storageEnabled ? archivesFragment : "");
    }

    private boolean bucketExists(String bucket) {
        boolean exists = false;
        try {
            exists =
                    HttpStatusCodeIdentifier.isSuccessCode(
                            storage.headBucket(HeadBucketRequest.builder().bucket(bucket).build())
                                    .sdkHttpResponse()
                                    .statusCode());
            logger.debugv("Storage bucket \"{0}\" exists? {1}", bucket, exists);
        } catch (Exception e) {
            logger.warn(e);
        }
        return exists;
    }

    protected int defineSelfCustomTarget() {
        if (selfId > 0) {
            return selfId;
        }
        var jp =
                given().basePath("/")
                        .log()
                        .all()
                        .contentType(ContentType.URLENC)
                        .formParam("connectUrl", SELF_JMX_URL)
                        .formParam("alias", SELFTEST_ALIAS)
                        .when()
                        .post("/api/v4/targets")
                        .then()
                        .log()
                        .all()
                        .extract()
                        .jsonPath();

        this.selfId = jp.getInt("id");
        this.selfJvmId = jp.getString("jvmId");

        return this.selfId;
    }

    protected JsonPath startSelfRecording(String name, String eventTemplate) {
        return startSelfRecording(name, Map.of("events", eventTemplate));
    }

    protected JsonPath startSelfRecording(String name, Map<String, Object> formParams) {
        // must have called defineSelfCustomTarget first!
        if (selfId < 1) {
            throw new IllegalStateException();
        }
        var spec = given().log().all().when().basePath("");
        formParams.forEach(spec::formParam);
        var jp =
                spec.pathParam("targetId", this.selfId)
                        .formParam("recordingName", name)
                        .formParam("replace", "ALWAYS")
                        .post("/api/v4/targets/{targetId}/recordings")
                        .then()
                        .log()
                        .all()
                        .and()
                        .assertThat()
                        .statusCode(201)
                        .and()
                        .extract()
                        .body()
                        .jsonPath();
        this.selfRecordingId = jp.getInt("remoteId");
        return jp;
    }

    protected void cleanupSelfRecording() {
        if (selfId < 1 || selfRecordingId < 1) {
            throw new IllegalStateException();
        }
        given().log()
                .all()
                .when()
                .basePath("")
                .pathParams("targetId", selfId, "remoteId", selfRecordingId)
                .delete("/api/v4/targets/{targetId}/recordings/{remoteId}")
                .then()
                .log()
                .all()
                .and()
                .assertThat()
                .statusCode(204);
    }

    protected void cleanupSelfActiveAndArchivedRecordings() {
        if (selfId > 0) {
            cleanupActiveAndArchivedRecordingsForTarget(this.selfId);
        }
        // If selfId <= 0, there's nothing to clean up, so just return
    }

    protected void cleanupActiveAndArchivedRecordingsForTarget(int... ids) {
        cleanupActiveAndArchivedRecordingsForTarget(Arrays.stream(ids).boxed().toList());
    }

    protected void cleanupActiveAndArchivedRecordingsForTarget(List<Integer> ids) {
        var variables = new HashMap<String, Object>();
        if (ids == null || ids.isEmpty()) {
            variables.put("targetIds", null);
        } else {
            variables.put("targetIds", ids);
        }
        Response response =
                given().basePath("/")
                        .body(Map.of("query", cleanupQuery(), "variables", variables))
                        .contentType(ContentType.JSON)
                        .log()
                        .all()
                        .when()
                        .post("/api/v4/graphql")
                        .then()
                        .log()
                        .all()
                        .and()
                        .assertThat()
                        .statusCode(200)
                        .extract()
                        .response();
        assertNoGraphQLErrors(response);
    }

    protected JsonPath graphql(String query) {
        Response response =
                given().log()
                        .all()
                        .when()
                        .basePath("")
                        .contentType(ContentType.JSON)
                        .body(Map.of("query", query))
                        .post("/api/v4/graphql")
                        .then()
                        .log()
                        .all()
                        .and()
                        .assertThat()
                        .statusCode(200)
                        .contentType(ContentType.JSON)
                        .extract()
                        .response();
        assertNoGraphQLErrors(response);
        return response.body().jsonPath();
    }

    public static void assertNoGraphQLErrors(Response response) {
        JsonObject body = new JsonObject(response.body().asString());
        assertThat(
                "GraphQL response must not contain errors", body.getValue("errors"), nullValue());
    }
}
