package io.github.pactproject.api;

/** A direct membership in an existing role. */
public record RoleMembership(String role, boolean inherit, boolean set) {
    public RoleMembership {
        if (role == null || role.isBlank() || role.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Membership role must be a non-blank role name");
        }
    }
}
