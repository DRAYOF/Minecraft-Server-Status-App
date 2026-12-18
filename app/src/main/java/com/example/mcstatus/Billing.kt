package com.example.mcstatus

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams

/**
 * The monthly cloud subscription, sold through Google Play Billing (Play requires it for digital subscriptions).
 *
 * Flow: Subscribe -> Google's payment sheet -> the purchase token goes to the tracker, which checks it with Google
 * itself before it gives this phone a key (so a purchase can't be faked on the phone). Only then is the purchase
 * acknowledged; Google refunds purchases that are never acknowledged within 3 days.
 * On every start the app also asks Play for subscriptions it already owns, so a reinstall or a payment that finished
 * while the app was closed gets connected without the user doing anything.
 *
 * The price shown comes from Google Play (set in the Play Console), never from the app.
 */
object Billing {
    /** The subscription's product ID in the Play Console (Monetize > Subscriptions). Must match exactly. */
    const val PRODUCT = "blockpulse_cloud"

    /** "$2.00/month" style price from Play, or null while loading / when Play isn't available. */
    val price = mutableStateOf<String?>(null)
    val busy = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val pending = mutableStateOf(false) // paid with a slow method (e.g. cash): waiting for Google
    /** Goes up when this phone just got its key from a subscription, so Settings refreshes. */
    val joined = mutableIntStateOf(0)

    private var client: BillingClient? = null
    private var details: ProductDetails? = null
    private lateinit var app: Context

    fun start(ctx: Context) {
        if (client != null) return
        app = ctx.applicationContext
        val c = BillingClient.newBuilder(app)
            .setListener { result, purchases ->
                when (result.responseCode) {
                    BillingResponseCode.OK -> handle(purchases.orEmpty())
                    BillingResponseCode.USER_CANCELED -> busy.value = false
                    BillingResponseCode.ITEM_ALREADY_OWNED -> restore()
                    else -> { busy.value = false; error.value = explain(result) }
                }
            }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection()
            .build()
        client = c
        c.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingResponseCode.OK) { loadProduct(); restore() }
            }
            override fun onBillingServiceDisconnected() {} // the library reconnects by itself
        })
    }

    private fun loadProduct() {
        val c = client ?: return
        val params = QueryProductDetailsParams.newBuilder().setProductList(
            listOf(QueryProductDetailsParams.Product.newBuilder().setProductId(PRODUCT).setProductType(ProductType.SUBS).build())
        ).build()
        c.queryProductDetailsAsync(params) { result, res ->
            if (result.responseCode != BillingResponseCode.OK) return@queryProductDetailsAsync
            val d = res.productDetailsList.firstOrNull() ?: return@queryProductDetailsAsync
            details = d
            val phase = baseOffer(d)?.pricingPhases?.pricingPhaseList?.lastOrNull()
            price.value = phase?.formattedPrice?.let { "$it/month" }
        }
    }

    /** The plain monthly plan (no special offer), else the first offer Play gives. */
    private fun baseOffer(d: ProductDetails) =
        d.subscriptionOfferDetails?.let { list -> list.firstOrNull { it.offerId == null } ?: list.firstOrNull() }

    /** Opens Google's payment sheet. */
    fun subscribe(activity: Activity) {
        error.value = null
        val c = client
        val d = details
        val offer = d?.let { baseOffer(it) }
        if (c == null || d == null || offer == null) {
            error.value = "Subscriptions aren't available right now. Check that Google Play is signed in, then try again."
            loadProduct()
            return
        }
        busy.value = true
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(
                listOf(BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d).setOfferToken(offer.offerToken).build())
            )
            .setObfuscatedAccountId(AppId.get(activity)) // lets the tracker match the payment to this App ID
            .build()
        val r = c.launchBillingFlow(activity, params)
        if (r.responseCode != BillingResponseCode.OK) { busy.value = false; error.value = explain(r) }
    }

    /** Subscriptions this Google account already has: connect them if this phone isn't connected through one yet. */
    fun restore() {
        val c = client ?: return
        c.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(ProductType.SUBS).build()) { result, list ->
            if (result.responseCode != BillingResponseCode.OK) return@queryPurchasesAsync
            val need = !Cloud.enabled(app) || Cloud.subEnded(app) || list.any { !it.isAcknowledged }
            if (need) handle(list)
        }
    }

    @Suppress("DEPRECATION") // Purchase.products: still works; the replacement API is new in 9.2
    private fun handle(purchases: List<Purchase>) {
        val mine = purchases.filter { PRODUCT in it.products }
        if (mine.isEmpty()) { busy.value = false; return }
        pending.value = mine.any { it.purchaseState == Purchase.PurchaseState.PENDING }
        val paid = mine.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
        if (paid.isEmpty()) { busy.value = false; return }
        Thread {
            for (p in paid) {
                val r = runCatching { Cloud.subscribe(app, p.purchaseToken) }
                r.onSuccess {
                    error.value = null
                    if (!p.isAcknowledged) acknowledge(p)
                    joined.intValue++
                }.onFailure { e -> error.value = if (e is Exception) Cloud.explain(e) else e.toString() }
            }
            busy.value = false
        }.start()
    }

    private fun acknowledge(p: Purchase) {
        val c = client ?: return
        c.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) { }
    }

    /** Google Play's own page to change or cancel the subscription. */
    fun manageUrl(ctx: Context) =
        "https://play.google.com/store/account/subscriptions?sku=$PRODUCT&package=${ctx.packageName}"

    private fun explain(r: BillingResult) = when (r.responseCode) {
        BillingResponseCode.BILLING_UNAVAILABLE, BillingResponseCode.SERVICE_UNAVAILABLE, BillingResponseCode.SERVICE_DISCONNECTED ->
            "Google Play billing isn't available right now. Try again later."
        BillingResponseCode.ITEM_UNAVAILABLE -> "The subscription isn't available in your country yet."
        BillingResponseCode.NETWORK_ERROR -> "No connection to Google Play. Check your internet."
        else -> r.debugMessage.ifBlank { "Google Play error ${r.responseCode}." }
    }
}
