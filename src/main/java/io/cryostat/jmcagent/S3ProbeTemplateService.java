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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import io.cryostat.ConfigProperties;
import io.cryostat.DeclarativeConfiguration;
import io.cryostat.StorageBuckets;
import io.cryostat.core.jmcagent.ProbeTemplate;
import io.cryostat.core.jmcagent.ProbeTemplateService;
import io.cryostat.storage.StorageConfiguration;
import io.cryostat.ws.MessagingServer;
import io.cryostat.ws.Notification;
import io.cryostat.ws.notifications.NotificationPayloads.ProbeTemplatePayload;
import io.cryostat.ws.notifications.NotificationPayloads.ProbeTemplateUploadedPayload;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.vertx.mutiny.core.eventbus.EventBus;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.xml.sax.SAXException;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.transfer.s3.S3TransferManager;
import software.amazon.awssdk.transfer.s3.model.UploadRequest;

/**
 * Implementation for JMC Agent event probe templates stored in S3 object storage.
 *
 * @see io.cryostat.events.S3TemplateService
 */
public class S3ProbeTemplateService implements ProbeTemplateService {

    @ConfigProperty(name = ConfigProperties.PROBE_TEMPLATES_DIR)
    Path dir;

    @Inject DeclarativeConfiguration declarativeConfiguration;
    @Inject S3Client storage;
    @Inject S3TransferManager transferManager;
    @Inject StorageBuckets storageBuckets;
    @Inject StorageConfiguration storageConfig;
    @Inject EventBus bus;
    @Inject Logger logger;

    private static final String TEMPLATE_DELETED_CATEGORY = "ProbeTemplateDeleted";
    private static final String TEMPLATE_UPLOADED_CATEGORY = "ProbeTemplateUploaded";

    void onStart(@Observes StartupEvent evt) {
        String bucket =
                storageConfig.getBucketName(
                        ConfigProperties.StorageResourceType.JMC_PROBE_TEMPLATES);
        storageBuckets
                .waitForAvailability(bucket)
                .whenCompleteAsync(
                        (created, t) -> {
                            if (!Boolean.TRUE.equals(created) || t != null) {
                                logger.warnv(
                                        t,
                                        "Storage bucket {0} did not become available for"
                                                + " declarative probe template upload",
                                        bucket);
                                return;
                            }
                            try {
                                declarativeConfiguration
                                        .walk(dir)
                                        .forEach(
                                                path -> {
                                                    try {
                                                        logger.debugv(
                                                                "Uploading probe template from {0}"
                                                                        + " to S3",
                                                                path.toString());
                                                        addTemplate(path, path.toString());
                                                    } catch (IOException | SAXException e) {
                                                        logger.error(e);
                                                    } catch (DuplicateProbeTemplateException e) {
                                                        logger.warn(e);
                                                    }
                                                });
                            } catch (IOException e) {
                                logger.warn(e);
                            }
                        });
    }

    @Override
    public List<ProbeTemplate> getTemplates() {
        String bucket =
                storageConfig.getBucketName(
                        ConfigProperties.StorageResourceType.JMC_PROBE_TEMPLATES);
        var paginator =
                storage.listObjectsV2Paginator(
                        ListObjectsV2Request.builder().bucket(bucket).build());
        return paginator.contents().stream()
                .map(
                        t -> {
                            try {
                                return convertObject(t.key());
                            } catch (Exception e) {
                                logger.error(e);
                                return null;
                            }
                        })
                .filter(Objects::nonNull)
                .toList();
    }

    public String getTemplateContent(String fileName) throws IOException, SAXException {
        return convertObject(fileName).serialize();
    }

    public void deleteTemplate(String templateName) {
        String bucket =
                storageConfig.getBucketName(
                        ConfigProperties.StorageResourceType.JMC_PROBE_TEMPLATES);
        if (!storage.headObject(
                        HeadObjectRequest.builder().bucket(bucket).key(templateName).build())
                .sdkHttpResponse()
                .isSuccessful()) {
            throw new NotFoundException();
        }
        if (storage.deleteObject(
                        DeleteObjectRequest.builder().bucket(bucket).key(templateName).build())
                .sdkHttpResponse()
                .isSuccessful()) {
            QuarkusTransaction.joiningExisting()
                    .run(
                            () ->
                                    io.cryostat.jmcagent.ProbeTemplate
                                            .<io.cryostat.jmcagent.ProbeTemplate>find(
                                                    "templateName = ?1", templateName)
                                            .firstResultOptional()
                                            .ifPresent(io.cryostat.jmcagent.ProbeTemplate::delete));
            bus.publish(
                    MessagingServer.class.getName(),
                    new Notification(
                            TEMPLATE_DELETED_CATEGORY, new ProbeTemplatePayload(templateName)));
        }
    }

    private InputStream getModel(String name) {
        String bucket =
                storageConfig.getBucketName(
                        ConfigProperties.StorageResourceType.JMC_PROBE_TEMPLATES);
        var req = GetObjectRequest.builder().bucket(bucket).key(name).build();
        return new BufferedInputStream(storage.getObject(req));
    }

    private ProbeTemplate convertObject(String fileName) throws IOException, SAXException {
        try (var stream = getModel(fileName)) {
            ProbeTemplate template = new ProbeTemplate();
            template.setFileName(fileName);
            template.deserialize(stream);
            return template;
        }
    }

    public ProbeTemplate addTemplate(Path path, String fileName) throws IOException, SAXException {
        try (var stream = new BufferedInputStream(Files.newInputStream(path))) {
            ProbeTemplate template = new ProbeTemplate();
            template.setFileName(fileName);
            template.deserialize(stream);
            var existing = getTemplates();
            if (existing.stream()
                    .anyMatch(t -> Objects.equals(t.getFileName(), template.getFileName()))) {
                throw new DuplicateProbeTemplateException(template.getFileName());
            }
            String bucket =
                    storageConfig.getBucketName(
                            ConfigProperties.StorageResourceType.JMC_PROBE_TEMPLATES);
            var reqBuilder =
                    PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(fileName)
                            .contentType(MediaType.APPLICATION_XML);
            var xml = template.serialize();
            transferManager
                    .upload(
                            UploadRequest.builder()
                                    .putObjectRequest(reqBuilder.build())
                                    .requestBody(AsyncRequestBody.fromString(xml))
                                    .build())
                    .completionFuture()
                    .join();

            QuarkusTransaction.joiningExisting()
                    .run(() -> io.cryostat.jmcagent.ProbeTemplate.of(fileName).persist());

            bus.publish(
                    MessagingServer.class.getName(),
                    new Notification(
                            TEMPLATE_UPLOADED_CATEGORY,
                            new ProbeTemplateUploadedPayload(template.getFileName(), xml)));
            return template;
        }
    }

    static class DuplicateProbeTemplateException extends IllegalArgumentException {
        DuplicateProbeTemplateException(String templateName) {
            super(String.format("Probe Template with name \"%s\" already exists", templateName));
        }
    }
}
