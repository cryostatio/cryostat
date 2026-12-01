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

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.openjdk.jmc.flightrecorder.configuration.IRecordingDescriptor;

import io.cryostat.AbstractTransactionalTestBase;
import io.cryostat.recordings.RecordingHelper.SnapshotCreationException;
import io.cryostat.resources.S3StorageResource;
import io.cryostat.targets.Target;
import io.cryostat.targets.TargetConnectionManager;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;

@QuarkusTest
@QuarkusTestResource(value = S3StorageResource.class, restrictToAnnotatedClass = true)
class RecordingHelperTest extends AbstractTransactionalTestBase {

    @Inject RecordingHelper recordingHelper;
    @Inject TargetConnectionManager connectionManager;
    @InjectSpy RemoteRecordingInputStreamFactory remoteRecordingStreamFactory;
    @InjectSpy BucketedArchivedRecordingMetadataService service;
    @InjectSpy S3Client storage;

    @ConfigProperty(name = "storage.buckets.archives.name")
    String archivesBucket;

    @Test
    void shouldListArchivedRecordingsAcrossJvmIdsWhenSourceTargetIsNull() throws Exception {
        UUID firstTargetId = defineSelfCustomTarget();
        assertThat(firstTargetId, notNullValue());

        Path firstRecording = Files.createTempFile("recording-helper-first-target", ".jfr");
        Path secondRecording = Files.createTempFile("recording-helper-second-target", ".jfr");
        Files.write(firstRecording, new byte[] {1, 2, 3, 4});
        Files.write(secondRecording, new byte[] {5, 6, 7, 8});

        try {
            String secondJvmId = "other-jvm-id";
            ActiveRecordings.Metadata metadata =
                    new ActiveRecordings.Metadata(Map.of("purpose", "query-all-archives"));

            recordingHelper.uploadArchivedRecording(
                    selfJvmId, new TestFileUpload("first-target.jfr", firstRecording), metadata);
            recordingHelper.uploadArchivedRecording(
                    secondJvmId,
                    new TestFileUpload("second-target.jfr", secondRecording),
                    metadata);

            List<ArchivedRecordings.ArchivedRecording> archivedRecordings =
                    recordingHelper.listArchivedRecordings((String) null);

            assertThat(archivedRecordings, hasSize(greaterThanOrEqualTo(2)));
            assertThat(
                    archivedRecordings.stream()
                            .map(ArchivedRecordings.ArchivedRecording::jvmId)
                            .toList(),
                    hasItems(selfJvmId, secondJvmId));

            ArchivedRecordings.ArchivedRecording secondTargetRecording =
                    archivedRecordings.stream()
                            .filter(r -> "second-target.jfr".equals(r.name()))
                            .findFirst()
                            .orElseThrow();

            assertThat(secondTargetRecording.jvmId(), is(secondJvmId));
        } finally {
            Files.deleteIfExists(firstRecording);
            Files.deleteIfExists(secondRecording);
        }
    }

    @Test
    void shouldRoundTripEncodedKeyForFilenameWithSlashes() {
        String encoded = recordingHelper.encodedKey("jvm", "dir/sub/file.jfr");
        assertThat(recordingHelper.decodedKey(encoded), is(Pair.of("jvm", "dir/sub/file.jfr")));
    }

    @Test
    void shouldPreserveSlashesInFilenameWhenListingArchivedRecordings() throws Exception {
        Path recordingFile = Files.createTempFile("recording-helper-slash", ".jfr");
        Files.write(recordingFile, new byte[] {1, 2, 3, 4});

        try {
            String jvmId = "slash-jvm-id";
            String filename = "dir/sub/slash-file.jfr";
            ActiveRecordings.Metadata metadata =
                    new ActiveRecordings.Metadata(Map.of("purpose", "slash-filename"));

            recordingHelper.uploadArchivedRecording(
                    jvmId, new TestFileUpload(filename, recordingFile), metadata);

            List<ArchivedRecordings.ArchivedRecording> all =
                    recordingHelper.listArchivedRecordings((String) null);
            List<ArchivedRecordings.ArchivedRecording> byJvm =
                    recordingHelper.listArchivedRecordings(jvmId);

            for (var listing : List.of(all, byJvm)) {
                ArchivedRecordings.ArchivedRecording found =
                        listing.stream()
                                .filter(r -> jvmId.equals(r.jvmId()))
                                .findFirst()
                                .orElseThrow();
                assertThat(found.name(), is(filename));
                assertThat(found.downloadUrl(), is(recordingHelper.downloadUrl(jvmId, filename)));
                assertThat(found.reportUrl(), is(recordingHelper.reportUrl(jvmId, filename)));
                assertThat(found.metadata().labels().get("purpose"), is("slash-filename"));
            }

            assertThat(
                    recordingHelper.getArchivedRecordingInfo(jvmId, filename).orElseThrow().name(),
                    is(filename));
        } finally {
            recordingHelper.deleteArchivedRecording("slash-jvm-id", "dir/sub/slash-file.jfr");
            Files.deleteIfExists(recordingFile);
        }
    }

    @Test
    void shouldIncludeConfiguredDurationInActiveRecordingMetadata() throws Exception {
        UUID recordingId = UUID.randomUUID();
        long startTime = 123456789L;
        long duration = 98765L;
        ActiveRecording recording = new ActiveRecording();
        recording.id = recordingId;
        recording.startTime = startTime;
        recording.duration = duration;
        recording.metadata = new ActiveRecordings.Metadata(Map.of("label", "value"));
        Target target = new Target();
        target.jvmId = selfJvmId;
        target.connectUrl = URI.create(SELF_JMX_URL);
        recording.target = target;

        ActiveRecordings.Metadata metadata =
                recordingHelper.createActiveRecordingMetadata(recording);

        assertThat(metadata.labels().get("label"), is("value"));
        assertThat(metadata.labels().get("connectUrl"), is(SELF_JMX_URL));
        assertThat(metadata.labels().get("jvmId"), is(selfJvmId));
        assertThat(
                metadata.labels().get(RecordingHelper.START_TIME_LABEL),
                is(String.valueOf(startTime)));
        assertThat(
                metadata.labels().get(RecordingHelper.DURATION_LABEL),
                is(String.valueOf(duration)));
        assertThat(
                metadata.labels().get(RecordingHelper.ACTIVE_RECORDING_ID_LABEL),
                is(String.valueOf(recordingId)));
    }

    @Test
    void shouldUseElapsedDurationInActiveRecordingMetadataForContinuousRecording()
            throws Exception {
        UUID recordingId = UUID.randomUUID();
        long startTime = Instant.now().minusSeconds(5).toEpochMilli();
        ActiveRecording recording = new ActiveRecording();
        recording.id = recordingId;
        recording.startTime = startTime;
        recording.duration = 0L;
        recording.metadata = new ActiveRecordings.Metadata(Map.of("label", "value"));
        Target target = new Target();
        target.jvmId = selfJvmId;
        target.connectUrl = URI.create(SELF_JMX_URL);
        recording.target = target;

        long before = Instant.now().toEpochMilli();
        ActiveRecordings.Metadata metadata =
                recordingHelper.createActiveRecordingMetadata(recording);
        long after = Instant.now().toEpochMilli();
        long actualDuration = Long.parseLong(metadata.labels().get(RecordingHelper.DURATION_LABEL));

        assertThat(actualDuration, greaterThanOrEqualTo(before - startTime));
        assertThat(actualDuration, lessThanOrEqualTo(after - startTime));
    }

    @Test
    void shouldUseMaxAgeAsDurationApproximationForContinuousRecording() throws Exception {
        UUID recordingId = UUID.randomUUID();
        long startTime = Instant.now().minusSeconds(3600).toEpochMilli();
        long maxAge = 5 * 60 * 1000L;
        ActiveRecording recording = new ActiveRecording();
        recording.id = recordingId;
        recording.startTime = startTime;
        recording.duration = 0L;
        recording.maxAge = maxAge;
        recording.metadata = new ActiveRecordings.Metadata(Map.of("label", "value"));
        Target target = new Target();
        target.jvmId = selfJvmId;
        target.connectUrl = URI.create(SELF_JMX_URL);
        recording.target = target;

        ActiveRecordings.Metadata metadata =
                recordingHelper.createActiveRecordingMetadata(recording);

        assertThat(
                metadata.labels().get(RecordingHelper.DURATION_LABEL), is(String.valueOf(maxAge)));
    }

    @Test
    void shouldPersistActiveRecordingIdWhenUploadingArchivedRecording() throws Exception {
        defineSelfCustomTarget();
        long remoteId =
                startSelfRecording("recording-helper-active-id", Map.of("events", "template=ALL"))
                        .getLong("remoteId");
        ActiveRecording activeRecording =
                QuarkusTransaction.requiringNew()
                        .call(
                                () ->
                                        ActiveRecording.find("remoteId", remoteId)
                                                .firstResultOptional()
                                                .map(ActiveRecording.class::cast)
                                                .orElseThrow());

        Path recordingFile = Files.createTempFile("recording-helper-active-id", ".jfr");
        Files.write(recordingFile, new byte[] {9, 8, 7, 6});

        try {
            ActiveRecordings.Metadata metadata =
                    new ActiveRecordings.Metadata(
                            Map.of(
                                    "purpose",
                                    "persist-active-id",
                                    RecordingHelper.ACTIVE_RECORDING_ID_LABEL,
                                    String.valueOf(activeRecording.id)));

            recordingHelper.uploadArchivedRecording(
                    selfJvmId,
                    new TestFileUpload("persist-active-id.jfr", recordingFile),
                    metadata);

            ArchivedRecordingInfo info =
                    QuarkusTransaction.requiringNew()
                            .call(
                                    () ->
                                            ArchivedRecordingInfo.find(
                                                            "jvmId = ?1 and filename = ?2",
                                                            selfJvmId,
                                                            "persist-active-id.jfr")
                                                    .firstResultOptional()
                                                    .map(ArchivedRecordingInfo.class::cast)
                                                    .orElseThrow());

            assertThat(info.activeRecordingId, is(activeRecording.id));
        } finally {
            cleanupSelfRecording();
            Files.deleteIfExists(recordingFile);
        }
    }

    @Test
    void shouldCloseRemoteSnapshotWhenStreamCannotBeOpened() throws Exception {
        UUID targetId = defineSelfCustomTarget();
        shutdownScheduler();

        Target target =
                QuarkusTransaction.requiringNew()
                        .call(() -> Target.<Target>find("id", targetId).singleResult());

        Mockito.doThrow(new IOException("openDirect failed"))
                .when(remoteRecordingStreamFactory)
                .openDirect(Mockito.any(), Mockito.any(), Mockito.any());

        assertThrows(
                SnapshotCreationException.class,
                () ->
                        recordingHelper
                                .createSnapshot(target)
                                .await()
                                .atMost(Duration.ofSeconds(30)));

        // the snapshot recording created on the remote target must not be left behind when the
        // stream cannot be opened
        List<String> remoteRecordings =
                connectionManager.executeConnectedTask(
                        target,
                        conn ->
                                conn.getService().getAvailableRecordings().stream()
                                        .map(IRecordingDescriptor::getName)
                                        .toList());
        assertThat(remoteRecordings, is(empty()));
    }

    @Test
    public void shouldCleanupWhenSnapshotPersistenceFails() throws Exception {
        UUID targetId = defineSelfCustomTarget();
        shutdownScheduler();

        // Mock ActiveRecording so we can throw when attempting to
        // persist the created ActiveRecording
        try (MockedStatic<ActiveRecording> recordingMock =
                Mockito.mockStatic(ActiveRecording.class)) {
            ActiveRecording mock = Mockito.mock(ActiveRecording.class);
            Mockito.doThrow(new RuntimeException("Failing to persist!"))
                    .when(mock)
                    .persistAndFlush();
            recordingMock.when(() -> ActiveRecording.from(any(), any(), any())).thenReturn(mock);

            Target target =
                    QuarkusTransaction.requiringNew()
                            .call(() -> Target.<Target>find("id", targetId).singleResult());

            assertThrows(
                    SnapshotCreationException.class,
                    () ->
                            recordingHelper
                                    .createSnapshot(target)
                                    .await()
                                    .atMost(Duration.ofSeconds(30)));

            List<String> remoteRecordings =
                    connectionManager.executeConnectedTask(
                            target,
                            conn ->
                                    conn.getService().getAvailableRecordings().stream()
                                            .map(IRecordingDescriptor::getName)
                                            .toList());
            assertThat(remoteRecordings, is(empty()));
        }
    }

    @Test
    public void shouldCleanupWhenSynthesizedUploadPersistenceFails() throws Exception {
        defineSelfCustomTarget();
        long remoteId =
                startSelfRecording("recording-helper-active-id", Map.of("events", "template=ALL"))
                        .getLong("remoteId");
        shutdownScheduler();

        ActiveRecording activeRecording =
                QuarkusTransaction.requiringNew()
                        .call(
                                () ->
                                        ActiveRecording.find("remoteId", remoteId)
                                                .firstResultOptional()
                                                .map(ActiveRecording.class::cast)
                                                .orElseThrow());

        Path recordingFile = Files.createTempFile("recording-helper-active-id", ".jfr");
        try {
            Files.write(recordingFile, new byte[] {9, 8, 7, 6});
            ActiveRecordings.Metadata metadata =
                    new ActiveRecordings.Metadata(
                            Map.of(
                                    "purpose",
                                    "persist-active-id",
                                    RecordingHelper.ACTIVE_RECORDING_ID_LABEL,
                                    String.valueOf(activeRecording.id)));

            // Mock ArchivedRecordingInfo so we can throw when attempting to
            // persist the created ArchivedRecording
            try (MockedStatic<ArchivedRecordingInfo> recordingMock =
                    Mockito.mockStatic(ArchivedRecordingInfo.class)) {
                ArchivedRecordingInfo mock = Mockito.mock(ArchivedRecordingInfo.class);
                Mockito.doThrow(new RuntimeException("Failing to persist!")).when(mock).persist();
                recordingMock
                        .when(() -> ArchivedRecordingInfo.of(any(), any(), any()))
                        .thenReturn(mock);

                // This is expected to rethrow the original exception, in this case
                // the runtime exception we initially threw.
                var key = RecordingHelper.archivedRecordingKey(selfJvmId, recordingFile.toString());
                DeleteObjectRequest requestBuilder =
                        DeleteObjectRequest.builder().bucket(archivesBucket).key(key).build();
                assertThrows(
                        RuntimeException.class,
                        () ->
                                recordingHelper.uploadSynthesizedRecording(
                                        selfJvmId,
                                        recordingFile,
                                        recordingFile.toString(),
                                        metadata));
                Mockito.verify(storage).deleteObject(requestBuilder);

                // Archives should not have anything.
                List<ArchivedRecordings.ArchivedRecording> archivedRecordings =
                        recordingHelper.listArchivedRecordings(selfJvmId);

                assertThat(archivedRecordings, hasSize(equalTo(0)));
            }
        } finally {
            Files.deleteIfExists(recordingFile);
        }
    }

    @Test
    public void shouldCleanupWhenSnapshotConstructionFails() throws Exception {
        UUID targetId = defineSelfCustomTarget();
        shutdownScheduler();

        try (MockedStatic<ActiveRecording> recordingMock =
                Mockito.mockStatic(ActiveRecording.class)) {
            recordingMock
                    .when(() -> ActiveRecording.from(any(), any(), any()))
                    .thenThrow(new RuntimeException("Failing to construct!"));

            Target target =
                    QuarkusTransaction.requiringNew()
                            .call(() -> Target.<Target>find("id", targetId).singleResult());

            assertThrows(
                    SnapshotCreationException.class,
                    () ->
                            recordingHelper
                                    .createSnapshot(target)
                                    .await()
                                    .atMost(Duration.ofSeconds(30)));

            List<String> remoteRecordings =
                    connectionManager.executeConnectedTask(
                            target,
                            conn ->
                                    conn.getService().getAvailableRecordings().stream()
                                            .map(IRecordingDescriptor::getName)
                                            .toList());
            assertThat(remoteRecordings, is(empty()));
        }
    }
}
