/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesUpdatedListener;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryProductDetailsResult;
import com.android.billingclient.api.QueryPurchasesParams;
import com.android.billingclient.api.UnfetchedProduct;

import java.util.Collections;
import java.util.List;

/**
 * Every field belongs to the main thread. The library does not say which thread a callback arrives
 * on, so each one hops to the main handler first.
 */
final class ProBilling implements PurchasesUpdatedListener {

    /** Changing it is a new product in the Play Console. */
    static final String PRODUCT_ID = "muralis_pro";

    private static final String TAG = "ProBilling";

    interface StatusListener {
        void onProStatus(String detail, boolean buyable);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final BillingClient client;

    private boolean owned;
    private String detail = "Checking Google Play…";
    /** Stored, because the screen that asks is often closed before the second answer. */
    private static final String NOT_OWNED_AT = "pro_not_owned_at_ms";
    private static final long RECHECK_MS = 5 * 60_000L;
    /** Only to show the price: cached details go stale and fail the purchase, so buy asks again. */
    private ProductDetails productForDisplay;
    private String productProblem;
    private boolean productAnswered;
    private StatusListener listener;
    private boolean connecting;
    /**
     * Google advises against quick retries. Static, so it outlives the activity, and on
     * elapsedRealtime, so a clock change does not move it.
     */
    private static long quietUntilMs;
    private static long quietMs;
    static final long QUIET_FIRST_MS = 60_000L;
    static final long QUIET_MAX_MS = 60 * 60_000L;
    /**
     * Purchase tokens with an acknowledgement in flight. A finished purchase arrives through
     * {@code onPurchasesUpdated} and through the query of the resuming activity, and Play refuses
     * both acknowledgements when they come at once.
     */
    private final java.util.Set<String> acknowledging = new java.util.HashSet<>();

    ProBilling(Context context) {
        // The client refuses to build without enableOneTimeProducts.
        this.context = context.getApplicationContext();
        client = BillingClient.newBuilder(this.context)
                .setListener(this)
                .enablePendingPurchases(PendingPurchasesParams.newBuilder()
                        .enableOneTimeProducts()
                        .build())
                .enableAutoServiceReconnection()
                .build();
    }

    void setListener(StatusListener statusListener) {
        listener = statusListener;
        publish();
        refresh();
    }

    void refresh() {
        if (android.os.SystemClock.elapsedRealtime() < quietUntilMs) {
            return;
        }
        if (client.isReady()) {
            askPlay();
            return;
        }
        if (connecting) {
            return;
        }
        connecting = true;
        client.startConnection(new BillingClientStateListener() {
            @Override
            public void onBillingSetupFinished(BillingResult result) {
                mainHandler.post(() -> {
                    connecting = false;
                    noteUnavailable(result);
                    if (result.getResponseCode() == BillingClient.BillingResponseCode.OK) {
                        askPlay();
                    } else {
                        // owned stays: a failed setup says nothing about the purchase, and only
                        // Play's own "not owned" ends Pro. That includes BILLING_UNAVAILABLE (no
                        // account, no Play).
                        report(unavailableSentence(result));
                    }
                });
            }

            @Override
            public void onBillingServiceDisconnected() {
                mainHandler.post(() -> connecting = false);
            }
        });
    }

    private void askPlay() {
        if (listener != null) {
            queryProductForDisplay();
        }
        queryPurchases();
    }

    private QueryProductDetailsParams productQuery() {
        return QueryProductDetailsParams.newBuilder()
                .setProductList(Collections.singletonList(
                        QueryProductDetailsParams.Product.newBuilder()
                                .setProductId(PRODUCT_ID)
                                .setProductType(BillingClient.ProductType.INAPP)
                                .build()))
                .build();
    }

    private void queryProductForDisplay() {
        client.queryProductDetailsAsync(productQuery(), (result, detailsResult) ->
                mainHandler.post(() -> {
                    productAnswered = true;
                    List<ProductDetails> found = detailsResult.getProductDetailsList();
                    if (result.getResponseCode() == BillingClient.BillingResponseCode.OK
                            && !found.isEmpty()) {
                        productForDisplay = found.get(0);
                        productProblem = null;
                    } else if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                        productForDisplay = null;
                        productProblem = unavailableSentence(result);
                    } else {
                        productForDisplay = null;
                        productProblem = unfetchedSentence(detailsResult);
                        Log.w(TAG, "Product " + PRODUCT_ID + " unfetched: " + productProblem);
                    }
                    report(statusSentence());
                }));
    }

    void buy(Activity activity) {
        // A person's own retry, which Google allows after BILLING_UNAVAILABLE.
        quietUntilMs = 0;
        client.queryProductDetailsAsync(productQuery(), (result, detailsResult) ->
                mainHandler.post(() -> {
                    if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                        report(unavailableSentence(result));
                        return;
                    }
                    productAnswered = true;
                    List<ProductDetails> found = detailsResult.getProductDetailsList();
                    if (found.isEmpty()) {
                        productForDisplay = null;
                        productProblem = unfetchedSentence(detailsResult);
                        report(productProblem);
                        return;
                    }
                    ProductDetails fresh = found.get(0);
                    productForDisplay = fresh;
                    productProblem = null;
                    BillingFlowParams.ProductDetailsParams.Builder line =
                            BillingFlowParams.ProductDetailsParams.newBuilder()
                                    .setProductDetails(fresh);
                    // Billing 8 throws on an empty offer token.
                    String offerToken = offerTokenOf(fresh);
                    if (offerToken != null) {
                        line.setOfferToken(offerToken);
                    }
                    BillingResult launch = client.launchBillingFlow(activity,
                            BillingFlowParams.newBuilder()
                                    .setProductDetailsParamsList(
                                            Collections.singletonList(line.build()))
                                    .build());
                    if (launch.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                        report(unavailableSentence(launch));
                    }
                }));
    }

    private static String unfetchedStatus(QueryProductDetailsResult detailsResult) {
        List<UnfetchedProduct> unfetched = detailsResult.getUnfetchedProductList();
        if (unfetched == null || unfetched.isEmpty()) {
            return null;
        }
        StringBuilder reasons = new StringBuilder();
        for (UnfetchedProduct entry : unfetched) {
            if (reasons.length() > 0) {
                reasons.append("; ");
            }
            reasons.append(entry.getProductId()).append(": ")
                    .append(statusName(entry.getStatusCode()));
        }
        return reasons.toString();
    }

    /**
     * UnfetchedProduct.StatusCode values, which are not BillingResponseCodes although the numbers
     * look alike.
     */
    private static String statusName(int statusCode) {
        switch (statusCode) {
            case UnfetchedProduct.StatusCode.PRODUCT_NOT_FOUND:
                return "no such product on this Play listing yet";
            case UnfetchedProduct.StatusCode.INVALID_PRODUCT_ID_FORMAT:
                return "the product id is not a valid one";
            case UnfetchedProduct.StatusCode.NO_ELIGIBLE_OFFER:
                return "no offer this account is eligible for";
            case UnfetchedProduct.StatusCode.UNKNOWN:
                return "Google Play gave no reason";
            default:
                return "status " + statusCode;
        }
    }

    private static String unfetchedSentence(QueryProductDetailsResult detailsResult) {
        String status = unfetchedStatus(detailsResult);
        return status == null ? "Google Play does not offer Muralis Pro to this device yet."
                : "Google Play did not return the product (" + status + ").";
    }

    private static ProductDetails.OneTimePurchaseOfferDetails offerOf(ProductDetails details) {
        List<ProductDetails.OneTimePurchaseOfferDetails> offers =
                details.getOneTimePurchaseOfferDetailsList();
        if (offers != null && !offers.isEmpty()) {
            return offers.get(0);
        }
        return details.getOneTimePurchaseOfferDetails();
    }

    private static String offerTokenOf(ProductDetails details) {
        ProductDetails.OneTimePurchaseOfferDetails offer = offerOf(details);
        String token = offer == null ? null : offer.getOfferToken();
        return token == null || token.isEmpty() ? null : token;
    }

    void detachListener() {
        listener = null;
    }

    /** The client holds a service binding, so onDestroy must call this. */
    void release() {
        listener = null;
        client.endConnection();
    }

    /**
     * With automatic reconnection the setup may succeed and a later query be the one that finds no
     * Play to ask.
     */
    private static void noteUnavailable(BillingResult result) {
        int code = result.getResponseCode();
        long now = android.os.SystemClock.elapsedRealtime();
        if (code == BillingClient.BillingResponseCode.OK) {
            quietMs = 0;
            quietUntilMs = 0;
        } else if ((code == BillingClient.BillingResponseCode.BILLING_UNAVAILABLE
                || code == BillingClient.BillingResponseCode.SERVICE_DISCONNECTED
                || code == BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE
                || code == BillingClient.BillingResponseCode.ERROR) && now >= quietUntilMs) {
            quietMs = quietMs == 0 ? QUIET_FIRST_MS : Math.min(quietMs * 2, QUIET_MAX_MS);
            quietUntilMs = now + quietMs;
        }
    }

    private void queryPurchases() {
        client.queryPurchasesAsync(
                QueryPurchasesParams.newBuilder()
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build(),
                (result, purchases) -> mainHandler.post(() -> {
                    noteUnavailable(result);
                    if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                        report(unavailableSentence(result));
                        return;
                    }
                    // The only list that speaks for the whole account, so the only one whose
                    // silence means "not owned".
                    handlePurchases(purchases, true);
                }));
    }

    private void logChange(boolean activeBefore) {
        boolean activeAfter = ProEntitlement.isActive(context);
        if (activeBefore != activeAfter) {
            Log.i(TAG, activeAfter ? "Muralis Pro arrived" : "Muralis Pro is gone");
        }
    }

    @Override
    public void onPurchasesUpdated(BillingResult result, List<Purchase> purchases) {
        mainHandler.post(() -> {
            int code = result.getResponseCode();
            if (code == BillingClient.BillingResponseCode.OK) {
                if (purchases != null) {
                    // This flow's purchases, not the account's: a buyer who backed out arrives here
                    // with none.
                    handlePurchases(purchases, false);
                } else {
                    // A documented combination: success with nothing attached.
                    queryPurchases();
                }
            } else if (code == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
                queryPurchases();
            } else {
                report(unavailableSentence(result));
            }
        });
    }

    private void handlePurchases(List<Purchase> purchases, boolean fullAccountQuery) {
        boolean activeBefore = ProEntitlement.isActive(context);
        boolean nowOwned = false;
        boolean pending = false;
        for (Purchase purchase : purchases) {
            if (!purchase.getProducts().contains(PRODUCT_ID)) {
                continue;
            }
            if (purchase.getPurchaseState() == Purchase.PurchaseState.PURCHASED) {
                nowOwned = true;
                ProEntitlement.record(context, purchase.getOriginalJson(),
                        purchase.getSignature());
                // Play refunds a purchase that is not acknowledged within three days.
                String token = purchase.getPurchaseToken();
                if (!purchase.isAcknowledged() && acknowledging.add(token)) {
                    client.acknowledgePurchase(
                            AcknowledgePurchaseParams.newBuilder()
                                    .setPurchaseToken(token)
                                    .build(),
                            ackResult -> mainHandler.post(() -> {
                                acknowledging.remove(token);
                                if (ackResult.getResponseCode()
                                        != BillingClient.BillingResponseCode.OK) {
                                    Log.w(TAG, "Purchase acknowledgement refused: "
                                            + ackResult.getResponseCode()
                                            + " " + ackResult.getDebugMessage()
                                            + "; the next query retries it");
                                }
                            }));
                }
            } else if (purchase.getPurchaseState() == Purchase.PurchaseState.PENDING) {
                pending = true;
            }
        }
        owned = nowOwned;
        // At once, without a grace period. Play can answer wrongly right after a boot, before the
        // Store has synced; the next query corrects that.
        if (fullAccountQuery && !nowOwned) {
            ProEntitlement.drop(context, "Google Play says this account does not own Pro");
        }
        logChange(activeBefore);
        if (fullAccountQuery) {
            boolean verified = nowOwned && ProEntitlement.verifiedHere(context);
            android.content.SharedPreferences runtime = KioskConfig.storageContext(context)
                    .getSharedPreferences("kiosk_runtime", Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            long notOwnedAt = runtime.getLong(NOT_OWNED_AT, 0L);
            if (!verified && FleetServer.wouldEndPro(context)) {
                // A wrong "not owned" right after a boot costs this panel a moment, but would end
                // Pro on every panel of the fleet, so the fleet hears it only when Play repeats it.
                if (notOwnedAt == 0L || notOwnedAt > now) {
                    runtime.edit().putLong(NOT_OWNED_AT, now).apply();
                    mainHandler.postDelayed(this::refresh, RECHECK_MS + 5_000L);
                    Log.i(TAG, "Google Play says not owned; asking again before the fleet hears it");
                } else if (now - notOwnedAt >= RECHECK_MS) {
                    runtime.edit().remove(NOT_OWNED_AT).apply();
                    Log.i(TAG, "Google Play says not owned again; the fleet hears it");
                    new Thread(() -> FleetServer.confirmTier(context, false), "MuralisProTier")
                            .start();
                }
            } else {
                runtime.edit().remove(NOT_OWNED_AT).apply();
                new Thread(() -> FleetServer.confirmTier(context, verified), "MuralisProTier")
                        .start();
            }
        }
        if (pending && !nowOwned) {
            report("A Pro purchase is pending; Google Play will complete the purchase.");
        } else {
            report(statusSentence());
        }
    }

    private String statusSentence() {
        if (owned) {
            return ProEntitlement.isActive(context)
                    ? "Muralis Pro is on this Google account."
                    : "Muralis Pro is on this Google account, but this panel could not verify the "
                            + "purchase.";
        }
        ProductDetails details = productForDisplay;
        if (details != null) {
            ProductDetails.OneTimePurchaseOfferDetails offer = offerOf(details);
            return offer == null ? "Muralis Pro is available."
                    : "Muralis Pro: " + offer.getFormattedPrice() + ", once.";
        }
        if (productAnswered && productProblem != null) {
            return productProblem;
        }
        return "Muralis Pro is not on this Google account.";
    }

    private String unavailableSentence(BillingResult result) {
        switch (result.getResponseCode()) {
            case BillingClient.BillingResponseCode.BILLING_UNAVAILABLE:
                return ProEntitlement.isActive(context)
                        ? "Muralis Pro stays on this panel. Google Play is not available here to "
                                + "check the purchase."
                        : "Google Play is not available here.";
            case BillingClient.BillingResponseCode.SERVICE_DISCONNECTED:
            case BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE:
            case BillingClient.BillingResponseCode.NETWORK_ERROR:
                // An idle panel's dropped connection and a device that cannot bill answer the same
                // here, so the words claim neither.
                return ProEntitlement.isActive(context)
                        ? "Muralis Pro stays on this panel. Google Play could not be reached to "
                                + "check the purchase."
                        : "Google Play could not be reached.";
            case BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED:
                return "Google Play on this device is too old to be asked.";
            default:
                return "Google Play refused (" + result.getResponseCode() + "): "
                        + result.getDebugMessage();
        }
    }

    private void report(String sentence) {
        detail = sentence;
        publish();
    }

    private void publish() {
        StatusListener current = listener;
        if (current != null) {
            current.onProStatus(detail, productForDisplay != null && !owned);
        }
    }
}
