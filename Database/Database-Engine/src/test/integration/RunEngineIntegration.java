package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.ClassNameFilter;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;

public final class RunEngineIntegration {

    public static void main(final String[] arguments) {
        final LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request();
        final String suite = arguments.length == 0 ? "baseline" : arguments[0];

        switch (suite) {
            case "query" -> request.selectors(DiscoverySelectors.selectClass(EntityQueryIntegrationTest.class));
            case "baseline", "all", "without-restarts" -> {
                request.selectors(DiscoverySelectors.selectPackage(RunEngineIntegration.class.getPackageName()));

                if (suite.equals("baseline")) {
                    request.filters(ClassNameFilter.excludeClassNamePatterns(".*EntityQueryIntegrationTest$"));
                } else if (suite.equals("without-restarts")) {
                    request.filters(ClassNameFilter.excludeClassNamePatterns(".*DockerBackendRestartTest$"));
                }
            }

            default -> throw new IllegalArgumentException("Unknown Engine suite: %s".formatted(suite));
        }

        run(request.build());
    }

    public static void run(final LauncherDiscoveryRequest request, final TestExecutionListener... listeners) {
        final SummaryGeneratingListener listener = new SummaryGeneratingListener();
        final Launcher launcher = LauncherFactory.create();

        if (listeners.length != 0) {
            launcher.registerTestExecutionListeners(listeners);
        }

        launcher.execute(request, listener, new TestExecutionListener() {

            @Override
            public void executionFinished(final TestIdentifier identifier, final TestExecutionResult result) {
                if (identifier.isTest() && identifier.getSource().orElse(null) instanceof final MethodSource source) {
                    System.out.printf("campaign_case,%s,%s,%s%n", source.getClassName(), source.getMethodName(), result.getStatus());
                }
            }
        });

        final TestExecutionSummary summary = listener.getSummary();
        final PrintWriter output = new PrintWriter(System.out, true);

        summary.printTo(output);
        summary.printFailuresTo(output);

        if (summary.getTestsFoundCount() == 0L || summary.getTotalFailureCount() != 0L || summary.getTestsSucceededCount() != summary.getTestsFoundCount()) {
            System.exit(1);
        }
    }
}