package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

public final class RunNumericalIntegration {

    public static void main(final String[] arguments) {
        RunEngineIntegration.run(LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClass(NumericalValuesTest.class), DiscoverySelectors.selectClass(NumericalRecoveryTest.class), DiscoverySelectors.selectClass(NumericalConcurrencyTest.class), DiscoverySelectors.selectClass(NumericalBackendTest.class)).build(), new TestExecutionListener() {

            @Override
            public void executionFinished(final TestIdentifier identifier, final TestExecutionResult result) {
                if (identifier.isTest() && identifier.getSource().orElse(null) instanceof final MethodSource source) {
                    System.out.printf("numerical_case,%s,%s%n", source.getMethodName(), result.getStatus());
                }
            }

            @Override
            public void executionSkipped(final TestIdentifier identifier, final String reason) {
                if (identifier.isTest() && identifier.getSource().orElse(null) instanceof final MethodSource source) {
                    System.out.printf("numerical_case,%s,SKIPPED%n", source.getMethodName());
                }
            }
        });
    }
}