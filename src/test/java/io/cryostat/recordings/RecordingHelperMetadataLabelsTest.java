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

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class RecordingHelperMetadataLabelsTest {

    @Test
    void shouldNotCapLabelsWithinLimit() {
        Map<String, String> labels = Map.of("a", "1", "b", "2");

        assertThat(RecordingHelper.capMetadataLabels(labels, 10), is(labels));
        assertThat(RecordingHelper.capMetadataLabels(labels, 2), is(labels));
    }

    @Test
    void shouldNotCapLabelsWhenLimitDisabled() {
        Map<String, String> labels = new HashMap<>();
        for (int i = 0; i < 20; i++) {
            labels.put("label" + i, "value" + i);
        }

        assertThat(RecordingHelper.capMetadataLabels(labels, 0), is(labels));
        assertThat(RecordingHelper.capMetadataLabels(labels, -1), is(labels));
    }

    @Test
    void shouldCapLabelsAtLimitKeepingArchiveLabelsFirst() {
        Map<String, String> labels = new HashMap<>();
        labels.put("connectUrl", "service:jmx:rmi:///jndi/rmi://localhost:0/jmxrmi");
        labels.put("jvmId", "some-jvm-id");
        labels.put(RecordingHelper.START_TIME_LABEL, "123");
        labels.put(RecordingHelper.DURATION_LABEL, "456");
        labels.put(RecordingHelper.ACTIVE_RECORDING_ID_LABEL, "7");
        labels.put("template.name", "Profiling");
        labels.put("template.type", "TARGET");
        for (int i = 0; i < 10; i++) {
            labels.put("user" + i, "value" + i);
        }

        Map<String, String> capped = RecordingHelper.capMetadataLabels(labels, 10);

        assertThat(capped, aMapWithSize(10));
        assertThat(
                capped.keySet(),
                hasItems(
                        "connectUrl",
                        "jvmId",
                        RecordingHelper.START_TIME_LABEL,
                        RecordingHelper.DURATION_LABEL,
                        RecordingHelper.ACTIVE_RECORDING_ID_LABEL,
                        "template.name",
                        "template.type"));
        // Remaining slots are filled deterministically in key order.
        assertThat(capped.keySet(), hasItems("user0", "user1", "user2"));
        assertThat(capped.keySet(), not(hasItem("user9")));
    }

    @Test
    void shouldCapUserLabelsDeterministicallyWithoutArchiveLabels() {
        Map<String, String> labels = new HashMap<>();
        for (int i = 0; i < 15; i++) {
            labels.put(String.format("label%02d", i), "value" + i);
        }

        Map<String, String> capped = RecordingHelper.capMetadataLabels(labels, 10);

        assertThat(capped, aMapWithSize(10));
        assertThat(capped.keySet(), hasItem("label09"));
        assertThat(capped.keySet(), not(hasItem("label10")));
    }
}
