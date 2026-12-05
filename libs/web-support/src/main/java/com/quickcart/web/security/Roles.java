package com.quickcart.web.security;

/** Keycloak realm roles of realm {@code quickcart} (infra/keycloak). Authorities are {@code ROLE_<role>}. */
public final class Roles {

    public static final String CUSTOMER = "customer";
    public static final String RIDER = "rider";
    public static final String OPS = "ops";
    public static final String ADMIN = "admin";

    private Roles() {
    }

    public static String authority(String role) {
        return "ROLE_" + role;
    }
}
