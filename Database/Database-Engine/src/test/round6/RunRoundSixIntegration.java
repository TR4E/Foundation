package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

public final class RunRoundSixIntegration {

    public static void main(final String[] arguments) {
        RunEngineIntegration.run(LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClass(RoundSixIntegrityTest.class)).build());
    }
}