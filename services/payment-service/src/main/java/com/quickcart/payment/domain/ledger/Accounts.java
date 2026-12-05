package com.quickcart.payment.domain.ledger;

import java.util.UUID;

public final class Accounts {

    public static final String PSP_CLEARING = "PSP_CLEARING";                   // ASSET: money the PSP owes us
    public static final String PLATFORM_COMMISSION = "PLATFORM_COMMISSION";     // REVENUE
    public static final String DELIVERY_FEE_REVENUE = "DELIVERY_FEE_REVENUE";   // REVENUE

    private Accounts() {
    }

    /** LIABILITY: what we owe the store. One account per store. */
    public static String merchantPayable(UUID storeId) {
        return "MERCHANT_PAYABLE:" + storeId;
    }
}
