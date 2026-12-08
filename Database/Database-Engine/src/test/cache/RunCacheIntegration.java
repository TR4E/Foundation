package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;

public final class RunCacheIntegration {

    public static void main(final String[] arguments) {
        final SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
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
                .build(), listener);

        final TestExecutionSummary summary = listener.getSummary();
        final PrintWriter output = new PrintWriter(System.out, true);
        summary.printTo(output);
        summary.printFailuresTo(output);

        if (summary.getTestsFoundCount() == 0L || summary.getTestsSucceededCount() != summary.getTestsFoundCount()) {
            System.exit(1);
        }
    }
}