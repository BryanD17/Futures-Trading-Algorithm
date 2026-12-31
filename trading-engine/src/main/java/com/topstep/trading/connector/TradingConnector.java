package com.topstep.trading.connector;

import com.topstep.trading.domain.Order;

/**
 * Interface for connecting to trading venues (Topstep, Rithmic, etc.).
 * Implementations handle connectivity, market data, and order execution.
 */
public interface TradingConnector {
    /**
     * Connect to the trading venue.
     */
    void connect() throws Exception;

    /**
     * Disconnect from the trading venue.
     */
    void disconnect();

    /**
     * Check if connected.
     */
    boolean isConnected();

    /**
     * Subscribe to market data for a symbol.
     * @param symbol Symbol to subscribe to (e.g., "ES", "NQ")
     * @param listener Listener for market data updates
     */
    void subscribeMarketData(String symbol, MarketDataListener listener);

    /**
     * Completed 30-minute bars of the last {@code days} calendar days, oldest first; time stamp = open of
     * the bar. Returned to the caller only, never delivered to a market data listener. Throws when part
     * of the range could not be fetched. Venues without history return an empty list.
     */
    default java.util.List<com.topstep.trading.domain.Candle> fetchThirtyMinuteBars(String symbol, int days) throws Exception {
        return java.util.List.of();
    }

    /**
     * Unsubscribe from market data for a symbol.
     */
    void unsubscribeMarketData(String symbol);

    /**
     * Submit an order.
     * @param order Order to submit
     * @param listener Listener for order updates
     * @return Order ID assigned by the venue
     */
    String submitOrder(Order order, OrderListener listener) throws Exception;

    /**
     * Submit an order that OPENS a new position (an entry). Venues that can
     * refuse an entry on an unconfirmed contract binding override this; the
     * default is a plain {@link #submitOrder}. Protective and closing orders
     * must keep using {@link #submitOrder} so they are never refused.
     */
    default String submitEntryOrder(Order order, OrderListener listener) throws Exception {
        return submitOrder(order, listener);
    }

    /**
     * Cancel an order.
     * @param orderId Order ID to cancel
     */
    void cancelOrder(String orderId) throws Exception;

    /**
     * Get account balance.
     */
    double getAccountBalance() throws Exception;

    /**
     * The account as the broker has it: balance and every execution since {@code since}, the owner's included.
     * Null when this venue cannot tell. Read only.
     */
    default AccountBooks fetchAccountBooks(java.time.Instant since) throws Exception { return null; }

    /** Hears the broker's id of every order this connector places. */
    default void setOrderPlacedListener(java.util.function.Consumer<String> listener) {}

    /**
     * Get the name of this connector.
     */
    String getName();
}
