package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

public final class RunCacheIntegration {

    public static void main(final String[] arguments) {
        RunEngineIntegration.run(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(LocalCacheTest.class),
                        DiscoverySelectors.selectClass(RedisCacheTest.class),
                        DiscoverySelectors.selectClass(CacheCoherenceTest.class),
                        DiscoverySelectors.selectClass(CacheConfigurationTest.class),
                        DiscoverySelectors.selectClass(CacheSchedulerTest.class),
                        DiscoverySelectors.selectClass(PinSnapshotRegistryTest.class),
                        DiscoverySelectors.selectClass(BulkSnapshotTest.class),
                        DiscoverySelectors.selectClass(TargetedRoutingTest.class),
                        DiscoverySelectors.selectClass(TargetedInterestTest.class),
                        DiscoverySelectors.selectClass(TargetedSubscriptionFailureTest.class))
                .build());
    }
}