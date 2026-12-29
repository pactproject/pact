package io.github.pactproject.postgresql.compile;

import java.util.regex.Pattern;
import java.util.Objects;

/** PostgreSQL identifier selector. Database and role names do not use this syntax. */
public record NameSelector(String exact, Pattern pattern, String like) {
    // Pattern itself uses reference equality. Recompiling the same rule must preserve its cache key.
    @Override public boolean equals(Object other) {
        return other instanceof NameSelector that && Objects.equals(exact, that.exact) && Objects.equals(like, that.like)
                && (pattern == that.pattern || pattern != null && that.pattern != null
                && pattern.flags() == that.pattern.flags() && pattern.pattern().equals(that.pattern.pattern()));
    }

    @Override public int hashCode() {
        return pattern == null ? Objects.hash(exact, like) : Objects.hash(exact, like, pattern.pattern(), pattern.flags());
    }

    public static NameSelector parse(String text) {
        if (text.isEmpty() || text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid PostgreSQL identifier selector");
        }
        StringBuilder literal = new StringBuilder();
        StringBuilder like = new StringBuilder();
        StringBuilder expression = new StringBuilder();
        boolean wildcard = false;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\\') {
                if (++i == text.length() || "*?\\".indexOf(text.charAt(i)) < 0) {
                    throw new IllegalArgumentException("Invalid escape in PostgreSQL selector: " + text);
                }
                current = text.charAt(i);
                literal.append(current);
                appendLiteral(like, current);
            } else if (current == '*' || current == '?') {
                wildcard = true;
                like.append(current == '*' ? '%' : '_');
                expression.append(Pattern.quote(literal.toString())).append(current == '*' ? ".*" : ".");
                literal.setLength(0);
            } else {
                literal.append(current);
                appendLiteral(like, current);
            }
        }
        if (!wildcard) return new NameSelector(literal.toString(), null, like.toString());
        expression.append(Pattern.quote(literal.toString()));
        return new NameSelector(null, Pattern.compile(expression.toString(), Pattern.DOTALL), like.toString());
    }

    public static String literalLike(String name) {
        var like = new StringBuilder();
        for (int i = 0; i < name.length(); i++) appendLiteral(like, name.charAt(i));
        return like.toString();
    }

    private static void appendLiteral(StringBuilder like, char current) {
        if (current == '%' || current == '_' || current == '!') like.append('!');
        like.append(current);
    }

    public boolean matches(String name) {
        return pattern == null ? exact.equals(name) : pattern.matcher(name).matches();
    }
}
