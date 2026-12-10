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
package io.cryostat.graphql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import io.cryostat.recordings.ActiveRecordings.Metadata;
import io.cryostat.recordings.ArchivedRecordings.ArchivedRecording;
import io.cryostat.recordings.RecordingHelper;
import io.cryostat.security.rbac.NamespaceAuthorizationHelper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Covers the aggregate-filtering pattern used by multi-target GraphQL queries: results spanning
 * several targets' namespaces are filtered down, per element, to the slice the caller is authorized
 * to see, rather than being rejected outright or returned unfiltered.
 */
@ExtendWith(MockitoExtension.class)
class ArchivedRecordingsTest {

    ArchivedRecordings archivedRecordings;

    RecordingHelper recordingHelper;
    NamespaceAuthorizationHelper namespaceAuthorizationHelper;

    @BeforeEach
    void setUp() {
        archivedRecordings = new ArchivedRecordings();
        recordingHelper = mock(RecordingHelper.class);
        namespaceAuthorizationHelper = mock(NamespaceAuthorizationHelper.class);

        archivedRecordings.recordingHelper = recordingHelper;
        archivedRecordings.namespaceAuthorizationHelper = namespaceAuthorizationHelper;
    }

    private ArchivedRecording archivedRecording(String jvmId, String name) {
        return new ArchivedRecording(
                jvmId,
                name,
                "download/" + name,
                "report/" + name,
                new Metadata(Map.of()),
                1024L,
                0L);
    }

    @Test
    void permissiveModeReturnsAllRecordingsUnfiltered() {
        ArchivedRecording a = archivedRecording("jvm-a", "recording-a");
        ArchivedRecording b = archivedRecording("jvm-b", "recording-b");
        when(recordingHelper.listArchivedRecordings((String) null)).thenReturn(List.of(a, b));
        when(namespaceAuthorizationHelper.isAuthorizedForJvmId(
                        any(), eq("archivedrecordings"), eq("read")))
                .thenReturn(true);

        var result = archivedRecordings.listArchivedRecordings(null);

        assertEquals(2, result.data.size());
    }

    @Test
    void openshiftModeFiltersOutUnauthorizedNamespaces() {
        ArchivedRecording authorized = archivedRecording("jvm-authorized", "recording-a");
        ArchivedRecording denied = archivedRecording("jvm-denied", "recording-b");
        when(recordingHelper.listArchivedRecordings((String) null))
                .thenReturn(List.of(authorized, denied));
        when(namespaceAuthorizationHelper.isAuthorizedForJvmId(
                        "jvm-authorized", "archivedrecordings", "read"))
                .thenReturn(true);
        when(namespaceAuthorizationHelper.isAuthorizedForJvmId(
                        "jvm-denied", "archivedrecordings", "read"))
                .thenReturn(false);

        var result = archivedRecordings.listArchivedRecordings(null);

        assertEquals(1, result.data.size());
        assertEquals("recording-a", result.data.get(0).name());
    }
}
