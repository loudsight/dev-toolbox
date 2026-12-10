package com.loudsight.syn.core.session;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What each Claude Code session cost in tokens, from its transcript. Long runs burn tokens through ever larger contexts
 * re-read from cache on every call, which only shows in the transcripts: per session, the number of model calls, the
 * largest context any one call carried (input + cache creation + cache read) and the cache-read tokens summed over all
 * calls. A transcript writes one line per content block of a response with the same {@code message.id} and usage, so a
 * response is counted once. Transcripts reach 100 MB, so they are streamed line by line and a line is parsed only when
 * it carries usage.
 */
public final class SessionUsage {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private SessionUsage() {
    }

    /** One session's totals. */
    public record Usage(String session, int calls, long peakContext, long cacheRead, long output) {
    }

    /** The sessions of {@code dir} whose transcript was modified on or after {@code from} (UTC), most cache-read tokens first. */
    public static List<Usage> report(Path dir, LocalDate from) {
        List<Usage> sessions = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(name -> name.toString().endsWith(".jsonl") && modifiedSince(name, from)).toList()) {
                sessions.add(read(file));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        sessions.sort(Comparator.comparingLong(Usage::cacheRead).reversed());
        return sessions;
    }

    private static boolean modifiedSince(Path file, LocalDate from) {
        try {
            return !Files.getLastModifiedTime(file).toInstant().atOffset(ZoneOffset.UTC).toLocalDate().isBefore(from);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String format(Usage usage) {
        return String.format(Locale.ROOT, "%-8s  %5d  %12s  %10s  %s", usage.session().substring(0, Math.min(8, usage.session().length())),
                usage.calls(), tokens(usage.peakContext()), tokens(usage.cacheRead()), tokens(usage.output()));
    }

    /** A token count as 1.2M, 34k or 567. */
    public static String tokens(long count) {
        return count >= 1_000_000 ? String.format(Locale.ROOT, "%.1fM", count / 1_000_000.0) : count >= 1_000 ? count / 1_000 + "k" : Long.toString(count);
    }

    public static Usage read(Path file) {
        Set<String> seen = new HashSet<>();
        int calls = 0;
        long peak = 0;
        long cacheRead = 0;
        long output = 0;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!line.contains("\"usage\"")) {
                    continue;
                }
                JsonNode message;
                try {
                    message = MAPPER.readTree(line).path("message");
                } catch (JacksonException e) {
                    continue;
                }
                JsonNode usage = message.path("usage");
                String id = message.path("id").asString("");
                if (usage.isMissingNode() || id.isEmpty() || !seen.add(id)) {
                    continue;
                }
                long read = usage.path("cache_read_input_tokens").asLong(0);
                long context = usage.path("input_tokens").asLong(0) + usage.path("cache_creation_input_tokens").asLong(0) + read;
                calls++;
                peak = Math.max(peak, context);
                cacheRead += read;
                output += usage.path("output_tokens").asLong(0);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String name = String.valueOf(file.getFileName());
        return new Usage(name.substring(0, name.length() - ".jsonl".length()), calls, peak, cacheRead, output);
    }
}
