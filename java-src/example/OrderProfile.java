package example;

import voucha.sdk.EffectSpec;
import voucha.sdk.ProcessProfile;
import voucha.sdk.ProfileBuilder;

/**
 * The order example's definition: two node types, four effects, one aggregation.
 *
 * <p>An order is placed with a list of lines. Each line reserves its stock; when
 * every line has either reserved or turned out to be unavailable, the order
 * either charges the customer and ships, or releases what was reserved and is
 * cancelled. The handlers are in {@link OrderHandlers}.
 */
public final class OrderProfile implements ProcessProfile {

    @Override
    public void define(ProfileBuilder p) {
        p.profile("order", "v1")

         .events("OrderPlaced", "OrderValid", "OrderRejected",
                 "ItemSettled", "AllItemsReserved", "SomeItemsUnavailable", "ItemsPending",
                 "PaymentCharged", "PaymentFailed", "ChargeRetry", "ChargeGaveUp",
                 "OrderCancelRequested",
                 "OrderShipped", "ShippingFailed",
                 "StockReleased", "StockReleaseFailed",
                 "ItemReserveCommanded", "ItemReserved", "ItemOutOfStock")

         // Reserve one line's stock. The warehouse deduplicates on the item id we
         // send, so an unknown outcome is simply tried again.
         .effect(EffectSpec.external("inventory.reserve")
                     .retrySafe()
                     .onCompletion("ItemReserved")
                     .onFailure("ItemOutOfStock"))

         // Release everything reserved for an order, keyed by order, so the
         // handler need not know which lines succeeded.
         .effect(EffectSpec.external("inventory.release")
                     .retrySafe()
                     .onCompletion("StockReleased")
                     .onFailure("StockReleaseFailed"))

         // Charging twice is the one thing that must never happen: an unknown
         // outcome is resolved by asking the payment provider, never by resending.
         // A failed charge is retried as a new intent, so the attempt number is
         // part of the key.
         .effect(EffectSpec.external("payment.charge")
                     .idempotencyKey("tree-id", "node-id", "attempt")
                     .query("payment.status")
                     .onCompletion("PaymentCharged")
                     .onFailure("PaymentFailed"))

         .effect(EffectSpec.external("shipping.dispatch")
                     .retrySafe()
                     .onCompletion("OrderShipped")
                     .onFailure("ShippingFailed"))

         .nodeType("Order")
             .mayContain("Item")
             // ORDER_RESERVE_ITEMS is the decision: every line settled and all reserved,
             // every line settled with some unavailable, or lines still pending. Its
             // auto transitions choose from the counters; ORDER_RESERVING is where the
             // items run, and each settling line brings the order back to decide.
             .states("ORDER_NEW", "ORDER_VALIDATING", "ORDER_RESERVE_ITEMS", "ORDER_RESERVING")
             // Charging is a composite state: entering it starts a charge, a failed
             // charge waits and retries inside it, and an operator may cancel the
             // order from anywhere inside it with one transition.
             .composite("ORDER_CHARGING", "ORDER_CHARGE_CALLING", "ORDER_CHARGE_CALLING", "ORDER_CHARGE_RETRY_WAIT")
             .states("ORDER_SHIPPING", "ORDER_RELEASING",
                     "ORDER_COMPLETED", "ORDER_CANCELLED", "ORDER_REJECTED", "ORDER_SHIPPING_FAILED")
             .initialState("ORDER_NEW")
             .terminalStates("ORDER_COMPLETED", "ORDER_CANCELLED", "ORDER_REJECTED", "ORDER_SHIPPING_FAILED")
             .failureState("ORDER_CANCELLED")
             .mayEmitEffects("inventory.release", "payment.charge", "shipping.dispatch")
             // What the order knows about its items: how many reserved, how many could not.
             .counter("items-reserved", "Item", "ITEM_RESERVED")
             .counter("items-unavailable", "Item", "ITEM_UNAVAILABLE")
             .hosts("Item", "ORDER_RESERVING")

         .nodeType("Item")
             .states("ITEM_NEW", "ITEM_RESERVING", "ITEM_RESERVED", "ITEM_UNAVAILABLE")
             .initialState("ITEM_NEW")
             .terminalStates("ITEM_RESERVED", "ITEM_UNAVAILABLE")
             .failureState("ITEM_UNAVAILABLE")
             .mayEmitEffects("inventory.reserve")

         // An item's settle event goes up to its order; until every item has
         // settled, the order's rule is not met and the event is ignored, not rejected.
         .routeUpward("ItemSettled", "Item", "Order");
    }
}
