import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

public final class SummarizeRoundFiveJfr {

    private static final Set<String> EVENTS = Set.of("jdk.ExecutionSample", "jdk.ObjectAllocationSample", "jdk.GarbageCollection", "jdk.GCPhasePause", "jdk.CPULoad", "jdk.ThreadCPULoad", "jdk.JavaMonitorEnter", "jdk.ThreadPark", "jdk.SocketRead", "jdk.SocketWrite", "jdk.VirtualThreadPinned", "jdk.ThreadStart", "jdk.ThreadEnd", "jdk.GCHeapSummary");
    private static final List<String> FRAMES = List.of("PropertyRegistry.matchesValue", "PropertyRegistry.changes", "CodeConverter.serialize", "PropertyRegistry.copy", "RedisEntityCodec.decode", "RedisStorage.get", "EntityHolder.findById", "InFlight.execute", "KeyLock.execute", "io.lettuce", "io.netty");

    public static void main(final String[] arguments) throws Exception {
        final List<Path> paths;

        try (final Stream<Path> files = Files.list(Path.of(arguments[0]))) {
            paths = files.filter(file -> file.getFileName().toString().endsWith(".jfr")).sorted().toList();
        }

        System.out.println("recording,event,stack_filter,samples,sum_event_duration_ms,sum_allocation_sample_weight");

        for (final Path path : paths) {
            summarize(path);
        }
    }

    private static void summarize(final Path path) throws Exception {
        final List<String> events = EVENTS.stream().sorted().toList();
        final long[][] counts = new long[events.size()][FRAMES.size() + 1];
        final long[][] durations = new long[events.size()][FRAMES.size() + 1];
        final long[][] allocation = new long[events.size()][FRAMES.size() + 1];

        try (final RecordingFile file = new RecordingFile(path)) {
            while (file.hasMoreEvents()) {
                final RecordedEvent entry = file.readEvent();
                final int event = events.indexOf(entry.getEventType().getName());

                if (event < 0) {
                    continue;
                }

                final long duration = entry.getDuration().toNanos();
                final long weight = entry.hasField("weight") ? entry.getLong("weight") : 0L;

                counts[event][0]++;
                durations[event][0] += duration;
                allocation[event][0] += weight;

                final RecordedStackTrace trace = entry.getStackTrace();
                if (trace == null) {
                    continue;
                }

                final List<String> frames = trace.getFrames().stream().map(frame -> frame.getMethod().getType().getName() + "." + frame.getMethod().getName()).toList();

                for (int index = 0; index < FRAMES.size(); index++) {
                    final String filter = FRAMES.get(index);

                    if (frames.stream().anyMatch(frame -> frame.contains(filter))) {
                        counts[event][index + 1]++;
                        durations[event][index + 1] += duration;
                        allocation[event][index + 1] += weight;
                    }
                }
            }
        }

        for (int index = 0; index < events.size(); index++) {
            for (int frame = 0; frame <= FRAMES.size(); frame++) {
                if (frame > 0 && counts[index][frame] == 0L) {
                    continue;
                }

                System.out.printf(Locale.ROOT, "%s,%s,%s,%d,%.6f,%d%n", path.getFileName(), events.get(index), frame == 0 ? "all" : FRAMES.get(frame - 1), counts[index][frame], durations[index][frame] / 1_000_000.0, allocation[index][frame]);
            }
        }
    }
}