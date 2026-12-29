package com.roshan.ledgerflow.auth;

public final class MerchantContext {

    private static final ThreadLocal<AuthenticatedMerchant> CURRENT = new ThreadLocal<>();

    private MerchantContext() {
    }

    public static void set(AuthenticatedMerchant merchant) {
        CURRENT.set(merchant);
    }

    public static AuthenticatedMerchant get() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
