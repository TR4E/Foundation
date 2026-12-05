package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;

public final class RunRoundSixIntegration {

    public static void main(final String[] arguments) {
        final SummaryGeneratingListener listener = new SummaryGeneratingListener();

        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClass(RoundSixIntegrityTest.class)).build(), listener);

        final TestExecutionSummary results = listener.getSummary();
        final PrintWriter output = new PrintWriter(System.out, true);

        results.printTo(output);
        results.printFailuresTo(output);

        if (results.getTestsFoundCount() == 0L || results.getTotalFailureCount() != 0L || results.getTestsSucceededCount() != results.getTestsFoundCount()) {
            System.exit(1);
        }
    }
}