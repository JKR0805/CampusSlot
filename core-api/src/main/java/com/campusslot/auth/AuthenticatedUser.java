package com.campusslot.auth;

import java.security.Principal;

public record AuthenticatedUser(Long id, String email, Role role) implements Principal {
    @Override
    public String getName() {
        return email;
    }

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
