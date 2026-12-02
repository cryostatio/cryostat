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
package io.cryostat.reports;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.cryostat.security.rbac.NamespaceAuthorizationHelper;

import io.quarkus.cache.Cache;
import io.quarkus.cache.CaffeineCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Confirms that {@link AnalysisReportAggregator#scrape(double)} delegates its per-jvmId
 * authorization check to the shared {@link NamespaceAuthorizationHelper}, rather than re-testing
 * the namespace-resolution/grant logic itself, which is covered by {@code
 * NamespaceAuthorizationHelperTest}.
 */
@ExtendWith(MockitoExtension.class)
class AnalysisReportAggregatorFilteringTest {

    AnalysisReportAggregator aggregator;

    NamespaceAuthorizationHelper namespaceAuthorizationHelper;
    Cache cache;
    CaffeineCache caffeineCache;

    @BeforeEach
    void setUp() {
        aggregator = new AnalysisReportAggregator();
        namespaceAuthorizationHelper = mock(NamespaceAuthorizationHelper.class);
        cache = mock(Cache.class);
        caffeineCache = mock(CaffeineCache.class);

        aggregator.namespaceAuthorizationHelper = namespaceAuthorizationHelper;
        aggregator.cache = cache;

        when(cache.as(CaffeineCache.class)).thenReturn(caffeineCache);
        when(caffeineCache.keySet()).thenReturn(java.util.Set.of("jvm-1"));
    }

    @Test
    void scrapeConsultsNamespaceAuthorizationHelperForEachCachedJvmId() {
        when(namespaceAuthorizationHelper.isAuthorizedForJvmId("jvm-1", "reports", "read"))
                .thenReturn(false);

        aggregator.scrape(-1).subscribe().asStream().toList();

        verify(namespaceAuthorizationHelper).isAuthorizedForJvmId("jvm-1", "reports", "read");
    }
}
