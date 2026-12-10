package io.github.pactproject.postgresql.compile;

import java.util.regex.Pattern;

/** PostgreSQL identifier selector. Database and role names do not use this syntax. */
public record NameSelector(String exact, Pattern pattern) {
    public static NameSelector parse(String text) {
        if (text.isEmpty() || text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid PostgreSQL identifier selector");
        }
        StringBuilder literal = new StringBuilder();
        StringBuilder expression = new StringBuilder();
        boolean wildcard = false;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\\') {
                if (++i == text.length() || "*?\\".indexOf(text.charAt(i)) < 0) {
                    throw new IllegalArgumentException("Invalid escape in PostgreSQL selector: " + text);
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

    public boolean matches(String name) {
        return pattern == null ? exact.equals(name) : pattern.matcher(name).matches();
    }
}
