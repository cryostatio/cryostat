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
package io.cryostat.diagnostic;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.cryostat.ConfigProperties;
import io.cryostat.Producers;
import io.cryostat.StorageBuckets;
import io.cryostat.asyncprofiler.AsyncProfilerRecording;
import io.cryostat.diagnostic.Diagnostics.HeapDump;
import io.cryostat.diagnostic.Diagnostics.ThreadDump;
import io.cryostat.diagnostic.HeapDumpsMetadataService.StorageMode;
import io.cryostat.diagnostic.UnifiedLogs.UnifiedLog;
import io.cryostat.diagnostic.UnifiedLogs.UnifiedLogEvent;
import io.cryostat.libcryostat.sys.Clock;
import io.cryostat.recordings.ActiveRecordings.Metadata;
import io.cryostat.storage.StorageConfiguration;
import io.cryostat.targets.AgentClient;
import io.cryostat.targets.AgentConnection;
import io.cryostat.targets.Target;
import io.cryostat.targets.Target.EventKind;
import io.cryostat.targets.Target.TargetDiscovery;
import io.cryostat.targets.TargetConnectionManager;
import io.cryostat.ws.MessagingServer;
import io.cryostat.ws.Notification;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.ConsumeEvent;
import io.smallrye.common.annotation.Identifier;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import io.vertx.ext.web.handler.HttpException;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import me.bechberger.jthreaddump.parser.ThreadDumpParser;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.Tag;
import software.amazon.awssdk.services.s3.model.Tagging;
import software.amazon.awssdk.transfer.s3.S3TransferManager;
import software.amazon.awssdk.transfer.s3.model.UploadFileRequest;
import software.amazon.awssdk.transfer.s3.model.UploadRequest;

@ApplicationScoped
public class DiagnosticsHelper {

    static final String THREAD_DUMP_DELETED = "ThreadDumpDeleted";
    static final String THREAD_DUMP_REQUESTED = "ThreadDumpRequested";
    static final String THREAD_DUMP_SUCCESS = "ThreadDumpSuccess";
    static final String THREAD_DUMP_METADATA = "ThreadDumpMetadataUpdated";
    public static final String DUMP_THREADS = "threadPrint";
    static final String DUMP_THREADS_TO_FIlE = "threadDumpToFile";
    static final String DUMP_HEAP = "dumpHeap";
    static final String HEAP_DUMP_REQUESTED = "HeapDumpRequested";
    static final String HEAP_DUMP_DELETED_NAME = "HeapDumpDeleted";
    static final String HEAP_DUMP_SUCCESS = "HeapDumpSuccess";
    static final String HEAP_DUMP_UPLOADED_NAME = "HeapDumpUploaded";
    static final String HEAP_DUMP_METADATA = "HeapDumpMetadataUpdated";
    static final String UNIFIED_LOG_UPLOADED_NAME = "UnifiedLogUploaded";
    static final String UNIFIED_LOG_DELETED_NAME = "UnifiedLogDeleted";
    static final String UNIFIED_LOG_METADATA = "UnifiedLogMetadataUpdated";
    private static final String VM_LOG_OPERATION = "vmLog";
    private static final String DIAGNOSTIC_BEAN_NAME = "com.sun.management:type=DiagnosticCommand";
    private static final String HOTSPOT_DIAGNOSTIC_BEAN_NAME =
            "com.sun.management:type=HotSpotDiagnostic";

    @ConfigProperty(name = ConfigProperties.ARCHIVED_HEAP_DUMP_REPORTS_STORAGE_CACHE_NAME)
    String heapDumpReportBucket;

    @ConfigProperty(name = ConfigProperties.STORAGE_METADATA_STORAGE_MODE)
    String metadataStorageMode;

    @ConfigProperty(name = ConfigProperties.CONNECTIONS_UPLOAD_TIMEOUT)
    Duration uploadFailedTimeout;

    @Inject
    @Identifier(Producers.BASE64_URL)
    Base64 base64Url;

    @Inject Instance<HeapDumpsMetadataService> heapDumpsMetadataService;
    @Inject Instance<ThreadDumpsMetadataService> threadDumpsMetadataService;
    @Inject Instance<UnifiedLogsMetadataService> unifiedLogsMetadataService;

    @Inject S3Client storage;
    @Inject S3TransferManager transferManager;
    @Inject StorageConfiguration storageConfig;
    @Inject Logger log;
    @Inject Clock clock;

    @Inject EventBus bus;
    @Inject TargetConnectionManager targetConnectionManager;
    @Inject StorageBuckets buckets;

    private ExecutorService uploadExecutor;

    void onStart(@Observes StartupEvent evt) {
        uploadExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @ConsumeEvent(value = Target.TARGET_JVM_DISCOVERY, blocking = true)
    void onTargetLost(TargetDiscovery event) {
        if (!EventKind.LOST.equals(event.kind())) {
            return;
        }
        Target target = event.serviceRef();
        QuarkusTransaction.requiringNew()
                .run(
                        () -> {
                            AsyncProfilerRecording.delete("target", target);
                            io.cryostat.diagnostic.HeapDump.delete("target", target);
                            io.cryostat.diagnostic.ThreadDump.delete("target", target);
                            io.cryostat.diagnostic.GarbageCollection.delete("target", target);
                            io.cryostat.diagnostic.UnifiedLog.delete("target", target);
                        });
    }

    public void dumpHeap(Target target, String requestId) {
        log.tracev(
                "Heap Dump request received for Target: {0} with jobId {1}", target.id, requestId);
        Object[] params = new Object[3];
        String[] signature = new String[] {String.class.getName(), boolean.class.getName()};
        // The agent will generate the filename on its side
        params[0] = "";
        params[1] = false;
        params[2] = requestId;
        // Heap Dump Retrieval is handled by a separate endpoint
        targetConnectionManager.executeConnectedTask(
                target,
                conn ->
                        conn.invokeMBeanOperation(
                                HOTSPOT_DIAGNOSTIC_BEAN_NAME,
                                DUMP_HEAP,
                                params,
                                signature,
                                Void.class),
                uploadFailedTimeout);
    }

    public String generateFileName(String jvmId, String uuid, String extension) {
        Target t =
                QuarkusTransaction.joiningExisting()
                        .call(() -> Target.getTargetByJvmId(jvmId))
                        .orElse(null);
        if (Objects.isNull(t)) {
            log.errorv("jvmId {0} failed to resolve to target. Defaulting to uuid.", jvmId);
            return uuid + extension;
        }
        return URLEncoder.encode(t.alias, StandardCharsets.UTF_8) + "_" + uuid + extension;
    }

    public ThreadDumpAnalysis analyzeThreadDump(String jvmId, String threadDumpId)
            throws IOException {
        try (InputStream stream = getThreadDumpStream(jvmId, threadDumpId)) {
            String content = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            return new ThreadDumpAnalysis(ThreadDumpParser.parse(content));
        } catch (IOException ioe) {
            log.errorv("Failed to parse thread dump", ioe);
            throw ioe;
        }
    }

    public void deleteHeapDump(String jvmId, String heapDumpId)
            throws BadRequestException, NoSuchKeyException {
        String key = heapDumpStorageKey(jvmId, heapDumpId);
        String heapDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.HEAP_DUMPS);
        storage.headObject(HeadObjectRequest.builder().bucket(heapDumpBucket).key(key).build());
        storage.deleteObject(DeleteObjectRequest.builder().bucket(heapDumpBucket).key(key).build());
        switch (storageMode()) {
            case TAGGING:
            // fall-through
            case METADATA:
                // no-op - the S3 instance will delete the tagging/metadata associated with the
                // object automatically
                break;
            case BUCKET:
                try {
                    heapDumpsMetadataService.get().delete(jvmId, heapDumpId);
                } catch (IOException ioe) {
                    log.warn(ioe);
                }
                break;
            default:
                throw new IllegalStateException();
        }

        QuarkusTransaction.joiningExisting()
                .run(() -> io.cryostat.diagnostic.HeapDump.delete("filename", heapDumpId));

        var event =
                new HeapDumpEvent(
                        EventCategory.HEAP_DUMP_DELETED,
                        HeapDumpEvent.Payload.of(
                                jvmId,
                                new HeapDump(
                                        jvmId,
                                        heapDumpDownloadUrl(jvmId, heapDumpId),
                                        heapDumpId,
                                        0,
                                        0,
                                        new Metadata(Map.of()))));
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(event.category().category(), event.payload()));
    }

    private List<S3Object> listObjectsWithPagination(ListObjectsV2Request request) {
        var paginator = storage.listObjectsV2Paginator(request);
        return paginator.contents().stream().toList();
    }

    public List<S3Object> listHeapDumpObjects() {
        return listHeapDumpObjects(null);
    }

    public List<S3Object> listHeapDumpObjects(String jvmId) {
        String heapDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.HEAP_DUMPS);
        String heapDumpDir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.HEAP_DUMPS)
                        .directoryName();
        String prefix = heapDumpDir + "/";
        if (StringUtils.isNotBlank(jvmId)) {
            prefix += jvmId;
        }
        var builder = ListObjectsV2Request.builder().bucket(heapDumpBucket).prefix(prefix);
        return listObjectsWithPagination(builder.build());
    }

    public List<HeapDump> getHeapDumps(String jvmId) {
        return listHeapDumpObjects(jvmId).stream()
                .map(
                        item -> {
                            try {
                                return convertHeapDump(item);
                            } catch (Exception e) {
                                log.error(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    public List<HeapDump> getHeapDumps(Target target) {
        return listHeapDumps(target).stream()
                .map(
                        item -> {
                            try {
                                return convertHeapDump(item);
                            } catch (Exception e) {
                                log.error(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    public ThreadDump dumpThreads(Target target, String format, String requestId) {
        if (!(format.equals(DUMP_THREADS) || format.equals(DUMP_THREADS_TO_FIlE))) {
            throw new IllegalArgumentException();
        }
        log.tracev(
                "Thread Dump request received for Target: {0} with format: {1}", target.id, format);
        final Object[] params = new Object[1];
        final String[] signature = new String[] {String[].class.getName()};
        return targetConnectionManager.executeConnectedTask(
                target,
                conn ->
                        addThreadDump(
                                target,
                                conn.invokeMBeanOperation(
                                        DIAGNOSTIC_BEAN_NAME,
                                        format,
                                        params,
                                        signature,
                                        String.class)),
                uploadFailedTimeout);
    }

    public void deleteThreadDump(String jvmId, String threadDumpId) {
        String key = threadDumpStorageKey(jvmId, threadDumpId);
        String threadDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.THREAD_DUMPS);
        storage.headObject(HeadObjectRequest.builder().bucket(threadDumpBucket).key(key).build());
        storage.deleteObject(
                DeleteObjectRequest.builder().bucket(threadDumpBucket).key(key).build());
        switch (storageMode()) {
            case TAGGING:
            // fall-through
            case METADATA:
                // no-op - the S3 instance will delete the tagging/metadata associated with the
                // object automatically
                break;
            case BUCKET:
                try {
                    threadDumpsMetadataService.get().delete(jvmId, threadDumpId);
                } catch (IOException ioe) {
                    log.warn(ioe);
                }
                break;
            default:
                throw new IllegalStateException();
        }

        QuarkusTransaction.joiningExisting()
                .run(() -> io.cryostat.diagnostic.ThreadDump.delete("filename", threadDumpId));

        var event =
                new ThreadDumpEvent(
                        EventCategory.DELETED,
                        ThreadDumpEvent.Payload.of(
                                new ThreadDump(
                                        jvmId,
                                        threadDumpDownloadUrl(jvmId, threadDumpId),
                                        threadDumpId,
                                        0,
                                        0,
                                        new Metadata(Map.of())),
                                ""));
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(event.category().category(), event.payload()));
    }

    public List<S3Object> listThreadDumpObjects() {
        return listThreadDumpObjects(null);
    }

    public List<S3Object> listThreadDumpObjects(String jvmId) {
        String threadDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.THREAD_DUMPS);
        String threadDumpDir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.THREAD_DUMPS)
                        .directoryName();
        String prefix = threadDumpDir + "/";
        if (StringUtils.isNotBlank(jvmId)) {
            prefix += jvmId;
        }
        var builder = ListObjectsV2Request.builder().bucket(threadDumpBucket).prefix(prefix);
        return listObjectsWithPagination(builder.build());
    }

    public void enableUnifiedLogging(Target target, String what, String decorators) {
        String args = String.format("what=%s decorators=%s", what, decorators);
        targetConnectionManager.executeConnectedTask(
                target,
                conn ->
                        conn.invokeMBeanOperation(
                                DIAGNOSTIC_BEAN_NAME,
                                VM_LOG_OPERATION,
                                new Object[] {new String[] {args}},
                                new String[] {String[].class.getName()},
                                Void.class),
                uploadFailedTimeout);
    }

    public void reconfigureUnifiedLogging(Target target, String what, String decorators) {
        enableUnifiedLogging(target, what, decorators);
    }

    public void disableUnifiedLogging(Target target) {
        targetConnectionManager.executeConnectedTask(
                target,
                conn ->
                        conn.invokeMBeanOperation(
                                DIAGNOSTIC_BEAN_NAME,
                                VM_LOG_OPERATION,
                                new Object[] {new String[] {"disable=true"}},
                                new String[] {String[].class.getName()},
                                Void.class),
                uploadFailedTimeout);
    }

    public AgentClient.UnifiedLogStatus unifiedLogStatus(Target target) {
        return targetConnectionManager.executeConnectedTask(
                target, conn -> ((AgentConnection) conn).unifiedLogStatus(), uploadFailedTimeout);
    }

    public Optional<UnifiedLogs.UnifiedLog> pullUnifiedLog(Target target) throws IOException {
        Optional<InputStream> streamOpt =
                targetConnectionManager.executeConnectedTask(
                        target,
                        conn -> ((AgentConnection) conn).pullUnifiedLog(),
                        uploadFailedTimeout);
        if (streamOpt.isEmpty()) {
            log.debugv("Agent returned no unified log content for target {0}", target.jvmId);
            return Optional.empty();
        }
        InputStream stream = streamOpt.get();
        String uuid = UUID.randomUUID().toString();
        String filename = generateFileName(target.jvmId, uuid, ".log");
        String key = unifiedLogStorageKey(target.jvmId, filename);
        String unifiedLogBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.UNIFIED_LOGS);
        log.tracev("Putting log into storage with key: {0}", key);
        var req =
                PutObjectRequest.builder()
                        .bucket(unifiedLogBucket)
                        .key(key)
                        .contentType(MediaType.TEXT_PLAIN)
                        .contentDisposition(String.format("attachment; filename=\"%s\"", filename));
        switch (storageMode()) {
            case TAGGING:
                req = req.tagging(createMetadataTagging(new Metadata(Map.of())));
                break;
            case METADATA:
                req = req.metadata(Map.of());
                break;
            case BUCKET:
                unifiedLogsMetadataService
                        .get()
                        .create(target.jvmId, filename, new Metadata(Map.of()));
                break;
            default:
                throw new IllegalStateException();
        }
        transferManager
                .upload(
                        UploadRequest.builder()
                                .putObjectRequest(req.build())
                                .requestBody(
                                        AsyncRequestBody.fromInputStream(
                                                stream, null, uploadExecutor))
                                .build())
                .completionFuture()
                .join();
        long size =
                storage.headObject(
                                HeadObjectRequest.builder()
                                        .bucket(unifiedLogBucket)
                                        .key(key)
                                        .build())
                        .contentLength();
        var result =
                new UnifiedLog(
                        target.jvmId,
                        unifiedLogDownloadUrl(target.jvmId, filename),
                        filename,
                        clock.now().getEpochSecond(),
                        size,
                        Metadata.empty());
        var event =
                new UnifiedLogEvent(
                        EventCategory.UNIFIED_LOG_UPLOADED,
                        UnifiedLogEvent.Payload.of(target.jvmId, result));
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(event.category().category(), event.payload()));
        return Optional.of(result);
    }

    public List<S3Object> listUnifiedLogObjects() {
        return listUnifiedLogObjects(null);
    }

    public List<S3Object> listUnifiedLogObjects(String jvmId) {
        String unifiedLogBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.UNIFIED_LOGS);
        String unifiedLogDir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.UNIFIED_LOGS)
                        .directoryName();
        String prefix = unifiedLogDir + "/";
        if (StringUtils.isNotBlank(jvmId)) {
            prefix += jvmId;
        }
        var builder = ListObjectsV2Request.builder().bucket(unifiedLogBucket).prefix(prefix);
        return listObjectsWithPagination(builder.build());
    }

    public InputStream getUnifiedLogStream(String encodedKey) {
        Pair<String, String> decodedKey = decodedKey(encodedKey);
        var key = unifiedLogStorageKey(decodedKey.getKey(), decodedKey.getValue());
        String unifiedLogBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.UNIFIED_LOGS);
        GetObjectRequest getRequest =
                GetObjectRequest.builder().bucket(unifiedLogBucket).key(key).build();
        return storage.getObject(getRequest);
    }

    public void deleteUnifiedLog(String jvmId, String logId) {
        String key = unifiedLogStorageKey(jvmId, logId);
        String unifiedLogBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.UNIFIED_LOGS);
        storage.headObject(HeadObjectRequest.builder().bucket(unifiedLogBucket).key(key).build());
        storage.deleteObject(
                DeleteObjectRequest.builder().bucket(unifiedLogBucket).key(key).build());
        switch (storageMode()) {
            case TAGGING:
            case METADATA:
                break;
            case BUCKET:
                try {
                    unifiedLogsMetadataService.get().delete(jvmId, logId);
                } catch (IOException ioe) {
                    log.warn(ioe);
                }
                break;
            default:
                throw new IllegalStateException();
        }
        var event =
                new UnifiedLogs.UnifiedLogEvent(
                        EventCategory.UNIFIED_LOG_DELETED,
                        UnifiedLogs.UnifiedLogEvent.Payload.of(
                                jvmId,
                                new UnifiedLog(
                                        jvmId,
                                        unifiedLogDownloadUrl(jvmId, logId),
                                        logId,
                                        0,
                                        0,
                                        Metadata.empty())));
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(event.category().category(), event.payload()));
    }

    public String unifiedLogDownloadUrl(String jvmId, String filename) {
        return String.format(
                "/api/v5/diagnostics/unified-logs/download/%s", encodedKey(jvmId, filename));
    }

    public List<io.cryostat.diagnostic.Diagnostics.UnifiedLog> getUnifiedLogs(String jvmId) {
        return listUnifiedLogObjects(jvmId).stream()
                .map(
                        item -> {
                            try {
                                return convertUnifiedLog(item);
                            } catch (Exception e) {
                                log.error(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    public List<io.cryostat.diagnostic.Diagnostics.UnifiedLog> getUnifiedLogs(Target target) {
        return listUnifiedLogObjects(target == null ? null : target.jvmId).stream()
                .map(
                        item -> {
                            try {
                                return convertUnifiedLog(item);
                            } catch (Exception e) {
                                log.error(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    private io.cryostat.diagnostic.Diagnostics.UnifiedLog convertUnifiedLog(S3Object object)
            throws Exception {
        String[] parts = object.key().split("/");
        String jvmId = parts[1];
        String filename = parts[2];
        Optional<Metadata> metadata = getUnifiedLogMetadata(storageKey(jvmId, filename));
        return new io.cryostat.diagnostic.Diagnostics.UnifiedLog(
                jvmId,
                unifiedLogDownloadUrl(jvmId, filename),
                filename,
                object.lastModified().getEpochSecond(),
                object.size(),
                metadata.orElse(new Metadata(Map.of())));
    }

    public List<ThreadDump> getThreadDumps(String jvmId) {
        return listThreadDumpObjects(jvmId).stream()
                .map(
                        item -> {
                            try {
                                return convertThreadDump(item);
                            } catch (Exception e) {
                                log.error(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    public List<ThreadDump> getThreadDumps(Target target) {
        return listThreadDumps(target).stream()
                .map(
                        item -> {
                            try {
                                return convertThreadDump(item);
                            } catch (Exception e) {
                                log.error(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    private HeapDump convertHeapDump(S3Object object) throws Exception {
        String[] parts = object.key().split("/");
        String jvmId = parts[1];
        String uuid = parts[2];
        Optional<Metadata> metadata = getHeapDumpMetadata(heapDumpStorageKey(jvmId, uuid));
        return new HeapDump(
                jvmId,
                heapDumpDownloadUrl(jvmId, uuid),
                uuid,
                object.lastModified().getEpochSecond(),
                object.size(),
                metadata.orElse(new Metadata(Map.of())));
    }

    private ThreadDump convertThreadDump(S3Object object) throws Exception {
        String[] parts = object.key().split("/");
        String jvmId = parts[1];
        String uuid = parts[2];
        Optional<Metadata> metadata = getThreadDumpMetadata(threadDumpStorageKey(jvmId, uuid));
        return new ThreadDump(
                jvmId,
                threadDumpDownloadUrl(jvmId, uuid),
                uuid,
                object.lastModified().getEpochSecond(),
                object.size(),
                metadata.orElse(new Metadata(Map.of())));
    }

    public ThreadDump addThreadDump(Target target, String content) throws IOException {
        String uuid = UUID.randomUUID().toString();
        String threadDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.THREAD_DUMPS);
        log.tracev(
                "Putting Thread dump into storage with key: {0}",
                threadDumpStorageKey(target.jvmId, uuid));
        var req =
                PutObjectRequest.builder()
                        .bucket(threadDumpBucket)
                        .key(threadDumpStorageKey(target.jvmId, uuid))
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .contentDisposition(
                                String.format(
                                        "attachment; filename=\"%s\"",
                                        generateFileName(target.jvmId, uuid, ".thread_dump")));

        switch (storageMode()) {
            case TAGGING:
                req = req.tagging(createMetadataTagging(new Metadata(Map.of())));
                break;
            case METADATA:
                req = req.metadata(Map.of());
                break;
            case BUCKET:
                threadDumpsMetadataService.get().create(target.jvmId, uuid, new Metadata(Map.of()));
                break;
            default:
                throw new IllegalStateException();
        }

        transferManager
                .upload(
                        UploadRequest.builder()
                                .putObjectRequest(req.build())
                                .requestBody(AsyncRequestBody.fromString(content))
                                .build())
                .completionFuture()
                .join();
        return new ThreadDump(
                target.jvmId,
                threadDumpDownloadUrl(target.jvmId, uuid),
                uuid,
                clock.now().getEpochSecond(),
                content.length(),
                new Metadata(Map.of()));
    }

    public HeapDump addHeapDump(
            String jvmId, FileUpload heapDump, String requestId, Metadata metadata)
            throws IOException {
        boolean uploadStarted = false;
        try {
            String filename = heapDump.fileName().strip();
            if (StringUtils.isBlank(filename)) {
                throw new BadRequestException();
            }
            if (!filename.endsWith(".hprof")) {
                filename = filename + ".hprof";
            }
            String heapDumpBucket =
                    storageConfig.getBucketName(ConfigProperties.StorageResourceType.HEAP_DUMPS);
            log.tracev(
                    "Putting Heap dump into storage with key: {0}",
                    heapDumpStorageKey(jvmId, filename));
            var req =
                    PutObjectRequest.builder()
                            .bucket(heapDumpBucket)
                            .key(heapDumpStorageKey(jvmId, filename))
                            .contentType(MediaType.APPLICATION_OCTET_STREAM)
                            .contentDisposition(
                                    String.format("attachment; filename=\"%s\"", filename));

            switch (storageMode()) {
                case TAGGING:
                    req = req.tagging(createMetadataTagging(metadata));
                    break;
                case METADATA:
                    req = req.metadata(metadata.labels());
                    break;
                case BUCKET:
                    heapDumpsMetadataService.get().create(jvmId, filename, metadata);
                    break;
                default:
                    throw new IllegalStateException();
            }

            // Capture the source file size before starting the upload, since the
            // temp file is deleted once the transfer reaches a terminal state.
            long fileSize = heapDump.filePath().toFile().length();
            var uploadFuture =
                    transferManager
                            .uploadFile(
                                    UploadFileRequest.builder()
                                            .putObjectRequest(req.build())
                                            .source(heapDump.filePath())
                                            .build())
                            .completionFuture();
            // Delete the temp file only after the transfer reaches a terminal
            // state (success or failure), even if we stop awaiting below due to
            // timeout. Deleting the source file while the transfer is still
            // reading it would race with the in-flight upload.
            uploadStarted = true;
            uploadFuture.whenComplete((res, err) -> deleteQuietly(heapDump.filePath()));

            Uni.createFrom()
                    .completionStage(uploadFuture)
                    .runSubscriptionOn(Infrastructure.getDefaultExecutor())
                    .await()
                    .atMost(uploadFailedTimeout);
            var dump =
                    new HeapDump(
                            jvmId,
                            heapDumpDownloadUrl(jvmId, filename),
                            filename,
                            clock.now().getEpochSecond(),
                            fileSize,
                            metadata);
            var event =
                    new HeapDumpEvent(
                            EventCategory.HEAP_DUMP_UPLOADED,
                            HeapDumpEvent.Payload.of(jvmId, dump));
            bus.publish(
                    MessagingServer.class.getName(),
                    new Notification(event.category().category(), event.payload()));

            return dump;
        } finally {
            // If the transfer never started (e.g. validation failed), clean up
            // the temp file here. Otherwise deletion is deferred to the upload's
            // completion callback registered above.
            if (!uploadStarted) {
                deleteQuietly(heapDump.filePath());
            }
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.delete(path);
        } catch (IOException ioe) {
            log.warn(ioe);
        }
    }

    public String threadDumpDownloadUrl(String jvmId, String filename) {
        return String.format(
                "/api/v5/diagnostics/thread-dump/download/%s", encodedKey(jvmId, filename));
    }

    public String heapDumpDownloadUrl(String jvmId, String filename) {
        return String.format(
                "/api/v5/diagnostics/heap-dump/download/%s", encodedKey(jvmId, filename));
    }

    public String encodedKey(String jvmId, String uuid) {
        Objects.requireNonNull(jvmId);
        Objects.requireNonNull(uuid);
        return base64Url.encodeAsString((storageKey(jvmId, uuid)).getBytes(StandardCharsets.UTF_8));
    }

    public static String storageKey(String jvmId, String uuid) {
        return (jvmId + "/" + uuid).strip();
    }

    public String storageKey(Pair<String, String> pair) {
        return storageKey(pair.getKey(), pair.getValue());
    }

    private String heapDumpStorageKey(String jvmId, String uuid) {
        String dir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.HEAP_DUMPS)
                        .directoryName();
        return (dir + "/" + storageKey(jvmId, uuid)).strip();
    }

    private String threadDumpStorageKey(String jvmId, String uuid) {
        String dir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.THREAD_DUMPS)
                        .directoryName();
        return (dir + "/" + storageKey(jvmId, uuid)).strip();
    }

    private String unifiedLogStorageKey(String jvmId, String uuid) {
        String dir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.UNIFIED_LOGS)
                        .directoryName();
        return (dir + "/" + storageKey(jvmId, uuid)).strip();
    }

    public InputStream getThreadDumpStream(String jvmId, String threadDumpID) {
        return getThreadDumpStream(encodedKey(jvmId, threadDumpID));
    }

    public InputStream getThreadDumpStream(String encodedKey) {
        Pair<String, String> decodedKey = decodedKey(encodedKey);
        var key = threadDumpStorageKey(decodedKey.getKey(), decodedKey.getValue());
        String threadDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.THREAD_DUMPS);
        GetObjectRequest getRequest =
                GetObjectRequest.builder().bucket(threadDumpBucket).key(key).build();
        return storage.getObject(getRequest);
    }

    public InputStream getHeapDumpStream(String jvmId, String heapDumpID) {
        return getHeapDumpStream(encodedKey(jvmId, heapDumpID));
    }

    public InputStream getHeapDumpStream(String encodedKey) {
        Pair<String, String> decodedKey = decodedKey(encodedKey);
        var key = heapDumpStorageKey(decodedKey.getKey(), decodedKey.getValue());
        String heapDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.HEAP_DUMPS);

        GetObjectRequest getRequest =
                GetObjectRequest.builder().bucket(heapDumpBucket).key(key).build();
        return storage.getObject(getRequest);
    }

    public Pair<String, String> decodedKey(String encodedKey) {
        String key = new String(base64Url.decode(encodedKey), StandardCharsets.UTF_8);
        String[] parts = key.split("/", 2);
        if (parts.length != 2) {
            throw new IllegalArgumentException();
        }
        return Pair.of(parts[0], parts[1]);
    }

    public List<S3Object> listThreadDumps(Target target) {
        String threadDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.THREAD_DUMPS);
        String threadDumpDir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.THREAD_DUMPS)
                        .directoryName();
        ListObjectsV2Request.Builder builder =
                ListObjectsV2Request.builder().bucket(threadDumpBucket);
        String prefix = threadDumpDir + "/";
        if (target != null) {
            String jvmId = target.jvmId;
            if (StringUtils.isNotBlank(jvmId)) {
                prefix += jvmId;
            }
        }
        builder = builder.prefix(prefix);
        return listObjectsWithPagination(builder.build());
    }

    public List<S3Object> listHeapDumps(Target target) {
        String heapDumpBucket =
                storageConfig.getBucketName(ConfigProperties.StorageResourceType.HEAP_DUMPS);
        String heapDumpDir =
                storageConfig
                        .getStorageInfo(ConfigProperties.StorageResourceType.HEAP_DUMPS)
                        .directoryName();
        var builder = ListObjectsV2Request.builder().bucket(heapDumpBucket);
        String prefix = heapDumpDir + "/";
        if (target != null) {
            String jvmId = target.jvmId;
            if (StringUtils.isNotBlank(jvmId)) {
                prefix += jvmId;
            }
        }
        builder = builder.prefix(prefix);
        return listObjectsWithPagination(builder.build());
    }

    public Optional<Metadata> getThreadDumpMetadata(String storageKey) {
        return getObjectMetadata(storageKey, ConfigProperties.StorageResourceType.THREAD_DUMPS);
    }

    public Optional<Metadata> getHeapDumpMetadata(String storageKey) {
        return getObjectMetadata(storageKey, ConfigProperties.StorageResourceType.HEAP_DUMPS);
    }

    public Optional<Metadata> getUnifiedLogMetadata(String storageKey) {
        return getObjectMetadata(storageKey, ConfigProperties.StorageResourceType.UNIFIED_LOGS);
    }

    // Labels Handling
    public Optional<Metadata> getObjectMetadata(
            String storageKey, ConfigProperties.StorageResourceType resourceType) {
        String storageBucket = storageConfig.getBucketName(resourceType);
        try {
            switch (storageMode()) {
                case TAGGING:
                    return Optional.of(
                            taggingToMetadata(
                                    storage.getObjectTagging(
                                                    GetObjectTaggingRequest.builder()
                                                            .bucket(storageBucket)
                                                            .key(storageKey)
                                                            .build())
                                            .tagSet()));
                case METADATA:
                    var resp =
                            storage.headObject(
                                    HeadObjectRequest.builder()
                                            .bucket(storageBucket)
                                            .key(storageKey)
                                            .build());
                    if (!resp.hasMetadata()) {
                        // Return an empty metadata map to support the case of
                        // dumps with no existing metadata. Cases of
                        // missing keys/other errors are distinguished by an empty optional
                        return Optional.of(new Metadata(Map.of()));
                    }
                    // Resp.metadata returns an immutable map which can break things
                    // later using computeIfAbsent, wrap it in a copy constructor.
                    return Optional.of(new Metadata(new HashMap<>(resp.metadata())));
                case BUCKET:
                    if (resourceType == ConfigProperties.StorageResourceType.THREAD_DUMPS) {
                        return threadDumpsMetadataService.get().read(storageKey);
                    } else if (resourceType == ConfigProperties.StorageResourceType.UNIFIED_LOGS) {
                        return unifiedLogsMetadataService.get().read(storageKey);
                    } else if (resourceType == ConfigProperties.StorageResourceType.HEAP_DUMPS) {
                        return heapDumpsMetadataService.get().read(storageKey);
                    }
                    throw new IllegalArgumentException(
                            "Unsupported resource type: " + resourceType);
                default:
                    throw new IllegalStateException();
            }
        } catch (NoSuchKeyException nske) {
            log.warn(nske);
            return Optional.empty();
        } catch (IOException ioe) {
            log.error(ioe);
            return Optional.empty();
        }
    }

    public static StorageMode storageMode(String name) {
        return Arrays.asList(StorageMode.values()).stream()
                .filter(s -> s.name().equalsIgnoreCase(name))
                .findFirst()
                .orElseThrow();
    }

    private String decodeBase64(String encoded) {
        return new String(base64Url.decode(encoded), StandardCharsets.UTF_8);
    }

    private StorageMode storageMode() {
        return storageMode(metadataStorageMode);
    }

    Tagging createMetadataTagging(Metadata metadata) {
        // TODO attach other metadata than labels somehow. Prefixed keys to create partitioning?
        var tags = new ArrayList<Tag>();
        tags.addAll(
                metadata.labels().entrySet().stream()
                        .map(
                                e ->
                                        Tag.builder()
                                                .key(
                                                        base64Url.encodeAsString(
                                                                e.getKey()
                                                                        .getBytes(
                                                                                StandardCharsets
                                                                                        .UTF_8)))
                                                .value(
                                                        base64Url.encodeAsString(
                                                                e.getValue()
                                                                        .getBytes(
                                                                                StandardCharsets
                                                                                        .UTF_8)))
                                                .build())
                        .toList());
        return Tagging.builder().tagSet(tags).build();
    }

    private Metadata taggingToMetadata(List<Tag> tagSet) {
        // TODO parse out other metadata than labels
        var labels = new HashMap<String, String>();
        for (var tag : tagSet) {
            var key = decodeBase64(tag.key());
            var value = decodeBase64(tag.value());
            labels.put(key, value);
        }
        return new Metadata(labels);
    }

    public HeadObjectResponse assertObjectExists(
            String jvmId, String filename, ConfigProperties.StorageResourceType resourceType) {
        String storageBucket = storageConfig.getBucketName(resourceType);
        var key = storageKey(jvmId, filename);
        var resp =
                storage.headObject(
                        HeadObjectRequest.builder().bucket(storageBucket).key(key).build());
        if (!resp.sdkHttpResponse().isSuccessful()) {
            throw new HttpException(
                    resp.sdkHttpResponse().statusCode(),
                    resp.sdkHttpResponse().statusText().orElse(""));
        }
        return resp;
    }

    public Metadata updateMetadata(
            String jvmId,
            String identifier,
            Map<String, String> metadata,
            ConfigProperties.StorageResourceType resourceType)
            throws IOException {
        String storageBucket = storageConfig.getBucketName(resourceType);
        String key = storageKey(jvmId, identifier);

        Metadata updatedMetadata = new Metadata(metadata);

        switch (storageMode()) {
            case TAGGING:
                Tagging tagging = createMetadataTagging(updatedMetadata);
                storage.putObjectTagging(
                        PutObjectTaggingRequest.builder()
                                .bucket(storageBucket)
                                .key(key)
                                .tagging(tagging)
                                .build());
                break;
            case METADATA:
                throw new BadRequestException(
                        String.format(
                                "Metadata updates are not supported with server configuration"
                                        + " %s=%s",
                                ConfigProperties.STORAGE_METADATA_STORAGE_MODE,
                                metadataStorageMode));
            case BUCKET:
                if (resourceType == ConfigProperties.StorageResourceType.THREAD_DUMPS) {
                    threadDumpsMetadataService.get().update(jvmId, identifier, updatedMetadata);
                } else if (resourceType == ConfigProperties.StorageResourceType.UNIFIED_LOGS) {
                    unifiedLogsMetadataService.get().update(jvmId, identifier, updatedMetadata);
                } else if (resourceType == ConfigProperties.StorageResourceType.HEAP_DUMPS) {
                    heapDumpsMetadataService.get().update(jvmId, identifier, updatedMetadata);
                } else {
                    throw new IllegalArgumentException(
                            "Unsupported resource type: " + resourceType);
                }
                break;
            default:
                throw new IllegalStateException();
        }

        return updatedMetadata;
    }

    public ThreadDump updateThreadDumpMetadata(
            String jvmId, String threadDumpId, Map<String, String> metadata) throws IOException {
        var response =
                assertObjectExists(
                        jvmId, threadDumpId, ConfigProperties.StorageResourceType.THREAD_DUMPS);
        Metadata updatedMetadata =
                updateMetadata(
                        jvmId,
                        threadDumpId,
                        metadata,
                        ConfigProperties.StorageResourceType.THREAD_DUMPS);

        long size = response.contentLength();
        long lastModified = response.lastModified().getEpochSecond();

        ThreadDump updatedDump =
                new ThreadDump(
                        jvmId,
                        threadDumpDownloadUrl(jvmId, threadDumpId),
                        threadDumpId,
                        lastModified,
                        size,
                        updatedMetadata);

        var event =
                new ThreadDumpEvent(
                        DiagnosticsHelper.EventCategory.THREAD_DUMP_METADATA_UPDATED,
                        new ThreadDumpEvent.Payload(jvmId, updatedDump, ""));
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(event.category().category(), event.payload()));

        return updatedDump;
    }

    public UnifiedLog updateUnifiedLogMetadata(
            String jvmId, String logId, Map<String, String> metadata) throws IOException {
        var response =
                assertObjectExists(jvmId, logId, ConfigProperties.StorageResourceType.UNIFIED_LOGS);
        Metadata updatedMetadata =
                updateMetadata(
                        jvmId, logId, metadata, ConfigProperties.StorageResourceType.UNIFIED_LOGS);

        long size = response.contentLength();
        long lastModified = response.lastModified().getEpochSecond();

        UnifiedLog updatedLog =
                new UnifiedLog(
                        jvmId,
                        unifiedLogDownloadUrl(jvmId, logId),
                        logId,
                        lastModified,
                        size,
                        updatedMetadata);

        var event =
                new UnifiedLogs.UnifiedLogEvent(
                        EventCategory.UNIFIED_LOG_METADATA_UPDATED,
                        UnifiedLogs.UnifiedLogEvent.Payload.of(jvmId, updatedLog));
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(event.category().category(), event.payload()));

        return updatedLog;
    }

    public HeapDump updateHeapDumpMetadata(
            String jvmId, String heapDumpId, Map<String, String> metadata) throws IOException {
        var response =
                assertObjectExists(
                        jvmId, heapDumpId, ConfigProperties.StorageResourceType.HEAP_DUMPS);
        Metadata updatedMetadata =
                updateMetadata(
                        jvmId,
                        heapDumpId,
                        metadata,
                        ConfigProperties.StorageResourceType.HEAP_DUMPS);

        long size = response.contentLength();
        long lastModified = response.lastModified().getEpochSecond();

        HeapDump updatedDump =
                new HeapDump(
                        jvmId,
                        heapDumpDownloadUrl(jvmId, heapDumpId),
                        heapDumpId,
                        lastModified,
                        size,
                        updatedMetadata);

        var event =
                new HeapDumpEvent(
                        DiagnosticsHelper.EventCategory.HEAP_DUMP_METADATA_UPDATED,
                        new HeapDumpEvent.Payload(jvmId, updatedDump));
        bus.publish(
                MessagingServer.class.getName(),
                new Notification(event.category().category(), event.payload()));

        return updatedDump;
    }

    public enum EventCategory {
        UNIFIED_LOG_UPLOADED(UNIFIED_LOG_UPLOADED_NAME),
        UNIFIED_LOG_DELETED(UNIFIED_LOG_DELETED_NAME),
        // ThreadDumpSuccess and HeapDumpSuccess ("CREATED") events are emitted by
        // LongRunningRequestGenerator
        DELETED(THREAD_DUMP_DELETED),
        CREATED(THREAD_DUMP_SUCCESS),
        HEAP_DUMP_DELETED(HEAP_DUMP_DELETED_NAME),
        HEAP_DUMP_UPLOADED(HEAP_DUMP_UPLOADED_NAME),
        THREAD_DUMP_METADATA_UPDATED(THREAD_DUMP_METADATA),
        HEAP_DUMP_METADATA_UPDATED(HEAP_DUMP_METADATA),
        UNIFIED_LOG_METADATA_UPDATED(UNIFIED_LOG_METADATA);

        private final String category;

        private EventCategory(String category) {
            this.category = category;
        }

        public String category() {
            return category;
        }
    }

    public record ThreadDumpEvent(EventCategory category, Payload payload) {
        public ThreadDumpEvent {
            Objects.requireNonNull(category);
            Objects.requireNonNull(payload);
        }

        public record Payload(String jvmId, ThreadDump threadDump, String jobId) {
            public Payload {
                Objects.requireNonNull(jvmId);
                Objects.requireNonNull(threadDump);
            }

            public static Payload of(ThreadDump dump, String jobId) {
                return new Payload(dump.jvmId(), dump, jobId);
            }
        }
    }

    public record HeapDumpEvent(EventCategory category, Payload payload) {
        public HeapDumpEvent {
            Objects.requireNonNull(category);
            Objects.requireNonNull(payload);
        }

        public record Payload(String jvmId, HeapDump heapDump) {
            public Payload {
                Objects.requireNonNull(jvmId);
                Objects.requireNonNull(heapDump);
            }

            public static Payload of(String jvmId, HeapDump heapDump) {
                return new Payload(jvmId, heapDump);
            }
        }
    }
}
