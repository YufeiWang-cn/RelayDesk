package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

/** Search the same sample labels shown by the console. Never rewrite a saved task title. */
record SampleTitle(String id, String title, String en) {
    private static final List<SampleTitle> ALL = load();

    private static List<SampleTitle> load() {
        try (var input = SampleTitle.class.getResourceAsStream("/sample-titles.json")) {
            return List.of(new ObjectMapper().readValue(input, SampleTitle[].class));
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    static String original(String id) {
        return ALL.stream().filter(row -> row.id.equals(id)).findFirst().orElseThrow().title;
    }

    static String search(String keyword, List<Object> args) {
        String term = keyword.strip().toLowerCase(Locale.ROOT);
        var matches = new StringJoiner(" OR ", " AND (", ")");
        matches.add("LOCATE(?, LOWER(summary_title || ' ' || task_id)) > 0");
        args.add(term);
        for (var sample : ALL) {
            String name = sample.en.toLowerCase(Locale.ROOT);
            if (name.contains(term)) {
                matches.add("(COALESCE(revision_origin, task_id) = ? AND summary_title = ?)");
                args.add(sample.id);
                args.add(sample.title);
            }
            if (("retry · " + name).contains(term)) {
                matches.add("(retry_origin = ? AND summary_title = ?)");
                args.add(sample.id);
                args.add("重试 · " + sample.title);
            }
        }
        if ("retry · ".contains(term) || term.startsWith("retry · ")) {
            matches.add("(retry_origin IS NOT NULL AND LOCATE(?, LOWER(REPLACE(summary_title, '重试 · ', 'retry · '))) > 0)");
            args.add(term);
        }
        return matches.toString();
    }
}
