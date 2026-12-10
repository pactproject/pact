package io.github.pactproject.artifactkeeper.sync;

import java.util.regex.Pattern;

/** Artifact Keeper target name selector. */
record NameSelector(String exact, Pattern pattern) {
    static NameSelector parse(String type, String text) {
        if (text.isEmpty() || text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid Artifact Keeper " + type + " selector");
        }
        StringBuilder literal = new StringBuilder();
        StringBuilder expression = new StringBuilder();
        boolean wildcard = false;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\\') {
                if (++i == text.length() || "*?\\".indexOf(text.charAt(i)) < 0) {
                    throw new IllegalArgumentException("Invalid escape in Artifact Keeper " + type + " selector: " + text);
                }
                literal.append(text.charAt(i));
            } else if (current == '*' || current == '?') {
                wildcard = true;
                expression.append(Pattern.quote(literal.toString())).append(current == '*' ? ".*" : ".");
                literal.setLength(0);
            } else {
                literal.append(current);
            }
        }
        if (!wildcard) return new NameSelector(literal.toString(), null);
        expression.append(Pattern.quote(literal.toString()));
        return new NameSelector(null, Pattern.compile(expression.toString(), Pattern.DOTALL));
    }

    boolean matches(String name) {
        return pattern == null ? exact.equals(name) : pattern.matcher(name).matches();
    }

    boolean isPattern() {
        return pattern != null;
    }
}
