package me.trae.foundation.database.engine.integration;

import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

import java.io.PrintWriter;
import java.util.List;

import static org.junit.platform.engine.discovery.ClassNameFilter.excludeClassNamePatterns;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

public final class RunHistoricalChecks {

    private static final String REDIS = "me.trae.foundation.database.redis.";
    private static final String ENGINE = "me.trae.foundation.database.engine.registry.";
    private static final String INTEGRATION = "me.trae.foundation.database.engine.integration.";

    public static void main(final String[] arguments) {
        final String round = arguments[0];
        final LauncherDiscoveryRequestBuilder builder = LauncherDiscoveryRequestBuilder.request();

        if (round.equals("3") || round.equals("4")) {
            final String excluded = round.equals("3") ? "RoundFiveIntegrityTest|Unified.*Test|BinaryConverterRegressionTest" : "RoundFiveIntegrityTest|Unified.*Test";

            builder.selectors(DiscoverySelectors.selectPackage(RunHistoricalChecks.class.getPackageName()));
            builder.filters(excludeClassNamePatterns(".*(%s)$".formatted(excluded)));
        } else {
            builder.selectors(selectors(round));
        }

        final SummaryGeneratingListener listener = new SummaryGeneratingListener();
        final TestExecutionListener cases = new TestExecutionListener() {

            @Override
            public void executionFinished(final TestIdentifier identifier, final TestExecutionResult result) {
                if (identifier.isTest() && identifier.getSource().orElse(null) instanceof final MethodSource source) {
                    System.out.printf("historical_case,%s,%s,%s,%s%n", round, source.getClassName(), source.getMethodName(), result.getStatus());
                }
            }
        };

        LauncherFactory.create().execute(builder.build(), listener, cases);

        final TestExecutionSummary summary = listener.getSummary();
        final PrintWriter output = new PrintWriter(System.out, true);
        summary.printTo(output);
        summary.printFailuresTo(output);

        if (summary.getTestsFoundCount() == 0L || summary.getTestsSucceededCount() != summary.getTestsFoundCount()) {
            System.exit(1);
        }
    }

    private static List<DiscoverySelector> selectors(final String round) {
        return switch (round) {
            case "1" -> List.of(
                    selectMethod(REDIS + "RedisStorageTest", "bulkAndConditionalOperationsPreserveDataAndKeyTypes"),
                    selectMethod(REDIS + "RedisEntityCodecTest", "entityWithoutConverterRoundTripsUsingUuidConstructor"),
                    selectMethod(INTEGRATION + "LocalEngineTest", "localUniqueIndexRejectsByteArraysWithDuplicateContent"),
                    selectMethod(INTEGRATION + "PersistentCacheTest", "duplicateSaveKeepsExistingMemoryProperty"),
                    selectMethod(ENGINE + "PropertyRegistryTest", "copyingAnUnchangedNestedArrayDoesNotMarkItsPropertyDirty")
            );
            case "2" -> List.of(
                    selectClass(INTEGRATION + "InterruptedWriteTest"),
                    selectClass(INTEGRATION + "RedisReservationRollbackTest"),
                    selectClass(INTEGRATION + "ConvertedLookupTest")
            );
            case "3-focused" -> List.of(
                    selectClass(INTEGRATION + "ConvertedReservationRecoveryTest"),
                    selectClass(INTEGRATION + "ReservationRecoveryConcurrencyTest"),
                    selectClass(INTEGRATION + "ReservationRecoveryRetryTest"),
                    selectClass(INTEGRATION + "MemoryReservationRecoveryTest")
            );
            case "shutdown-resources" -> List.of(selectClass(INTEGRATION + "UnifiedShutdownResourceTest"));
            case "shutdown-ordering" -> List.of(selectClass(INTEGRATION + "UnifiedHolderShutdownOrderingTest"));
            default -> throw new IllegalArgumentException("Unknown historical check: " + round);
        };
    }
}