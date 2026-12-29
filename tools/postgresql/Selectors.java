package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.compile.NameSelector;

import java.util.*;
import java.util.regex.Pattern;

/** Only replace a group when the mask covers exactly that group in the full parent catalog. */
final class Selectors {
    private static final Pattern SUFFIX = Pattern.compile("[0-9]+$");

    static String literal(String name) {
        return name.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?");
    }

    static List<String> compact(SortedSet<String> selected, Set<String> catalog) {
        if (!catalog.containsAll(selected)) throw new IllegalArgumentException("Incomplete object catalog");
        if (selected.size() < 3) return selected.stream().map(Selectors::literal).toList();
        if (selected.size() == catalog.size()) return List.of("*");

        // Test broad prefixes first, then fixed-width numeric series under mixed prefixes.
        var groups = new TreeMap<String, List<String>>(Comparator.comparingInt(String::length)
                .thenComparing(Comparator.naturalOrder()));
        for (String name : catalog) {
            for (int i = 1; i < name.length(); i++) {
                if ("_-.".indexOf(name.charAt(i)) >= 0) {
                    var prefix = literal(name.substring(0, i + 1));
                    groups.computeIfAbsent(prefix + "*", ignored -> new ArrayList<>()).add(name);
                }
            }
            var digits = SUFFIX.matcher(name);
            if (digits.find() && digits.start() > 0) {
                String mask = literal(name.substring(0, digits.start())) + "?".repeat(digits.group().length());
                groups.computeIfAbsent(mask, ignored -> new ArrayList<>()).add(name);
            }
        }
        var rest = new TreeSet<>(selected);
        var result = new ArrayList<String>();
        for (var entry : groups.entrySet()) {
            var names = entry.getValue();
            if (names.size() < 3 || !rest.containsAll(names)) continue;
            // '?' can also match letters and punctuation.
            if (entry.getKey().endsWith("?")) {
                var selector = NameSelector.parse(entry.getKey());
                if (catalog.stream().filter(selector::matches).count() != names.size()) continue;
            }
            result.add(entry.getKey());
            rest.removeAll(names);
        }
        rest.forEach(name -> result.add(literal(name)));
        return result;
    }
}
