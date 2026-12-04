package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;

public final class RunEngineIntegration {

    public static void main(final String[] arguments) {
        final SummaryGeneratingListener listener = new SummaryGeneratingListener();

        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectPackage(RunEngineIntegration.class.getPackageName()))
                .build(), listener);

        final TestExecutionSummary summary = listener.getSummary();
        final PrintWriter output = new PrintWriter(System.out, true);

        summary.printTo(output);
        summary.printFailuresTo(output);

        if (summary.getTestsFoundCount() == 0L || summary.getTotalFailureCount() > 0L) {
            System.exit(1);
        }
    }
}