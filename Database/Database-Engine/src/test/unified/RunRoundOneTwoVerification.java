package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;

import static org.junit.platform.engine.discovery.ClassNameFilter.excludeClassNamePatterns;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectPackage;

public final class RunRoundOneTwoVerification {

    public static void main(final String[] arguments) {
        final String suite = arguments[0];
        final LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request();

        switch (suite) {
            case "existing" -> request.selectors(selectPackage(RunRoundOneTwoVerification.class.getPackageName())).filters(excludeClassNamePatterns(".*Unified.*Test$"));
            case "added" -> request.selectors(selectClass(UnifiedLegacySharedScopeTest.class), selectClass(UnifiedLegacyConvertedGroupTest.class), selectClass(UnifiedLegacyMixedContentionTest.class), selectClass(UnifiedLegacyPoolPressureTest.class));
            default -> throw new IllegalArgumentException("Unknown reconstructed suite: %s".formatted(suite));
        }

        final SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request.build(), listener, new TestExecutionListener() {

            @Override
            public void executionFinished(final TestIdentifier identifier, final TestExecutionResult result) {
                report(identifier, result.getStatus().name());
            }

            @Override
            public void executionSkipped(final TestIdentifier identifier, final String reason) {
                report(identifier, "SKIPPED");
            }
        });

        final TestExecutionSummary summary = listener.getSummary();
        final PrintWriter output = new PrintWriter(System.out, true);

        summary.printTo(output);
        summary.printFailuresTo(output);

        if (summary.getTestsFoundCount() == 0L || summary.getTestsFoundCount() != summary.getTestsSucceededCount()) {
            System.exit(1);
        }
    }

    private static void report(final TestIdentifier identifier, final String outcome) {
        if (identifier.isTest() && identifier.getSource().orElse(null) instanceof final MethodSource source) {
            System.out.printf("round12_case,%s,%s,%s,%s%n", source.getClassName(), source.getMethodName(), identifier.getUniqueId(), outcome);
        }
    }
}