package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

import static org.junit.platform.engine.discovery.ClassNameFilter.excludeClassNamePatterns;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectPackage;

public final class RunRoundOneTwoVerification {

    public static void main(final String[] arguments) {
        final String suite = arguments[0];
        final LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request();

        switch (suite) {
            case "existing", "existing-without-restarts" -> {
                request.selectors(selectPackage(RunRoundOneTwoVerification.class.getPackageName())).filters(excludeClassNamePatterns(".*(Unified.*Test|EntityQueryIntegrationTest)$"));

                if (suite.equals("existing-without-restarts")) {
                    request.filters(excludeClassNamePatterns(".*DockerBackendRestartTest$"));
                }
            }
            case "added" -> request.selectors(selectClass(UnifiedLegacySharedScopeTest.class), selectClass(UnifiedLegacyConvertedGroupTest.class), selectClass(UnifiedLegacyMixedContentionTest.class), selectClass(UnifiedLegacyPoolPressureTest.class));
            default -> throw new IllegalArgumentException("Unknown reconstructed suite: %s".formatted(suite));
        }

        RunEngineIntegration.run(request.build(), new TestExecutionListener() {

            @Override
            public void executionFinished(final TestIdentifier identifier, final TestExecutionResult result) {
                report(identifier, result.getStatus().name());
            }

            @Override
            public void executionSkipped(final TestIdentifier identifier, final String reason) {
                report(identifier, "SKIPPED");
            }
        });

    }

    private static void report(final TestIdentifier identifier, final String outcome) {
        if (identifier.isTest() && identifier.getSource().orElse(null) instanceof final MethodSource source) {
            System.out.printf("round12_case,%s,%s,%s,%s%n", source.getClassName(), source.getMethodName(), identifier.getUniqueId(), outcome);
        }
    }
}