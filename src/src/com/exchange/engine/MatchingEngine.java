package com.exchange.engine;

import com.exchange.exception.InvalidOrderException;
import com.exchange.exception.OrderNotFoundException;
import com.exchange.model.Order;
import com.exchange.model.OrderType;
import com.exchange.model.Side;
import com.exchange.model.Trade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Matches incoming orders against the resting book using price-time priority.
 * Trades execute at the resting order's price. Single-threaded by design.
 */
public class MatchingEngine {
    private final Map<String, OrderBook> books = new HashMap<>();
    private final List<Trade> tradeLog = new ArrayList<>();
    private final Map<Long, String> restingSymbol = new HashMap<>(); // order id -> symbol, for cancel
    private final List<EngineListener> listeners = new ArrayList<>();

    public void addListener(EngineListener listener) {
        listeners.add(listener);
    }

    /** Submits an order and returns the trades it produced (possibly empty). */
    public List<Trade> submit(Order in) {
        if (in == null) throw new InvalidOrderException("Order must not be null");

        OrderBook book = books.computeIfAbsent(in.symbol, s -> new OrderBook());
        TreeMap<Long, Deque<Order>> opposite = book.sideOf(in.side.opposite());
        List<Trade> trades = new ArrayList<>();

        while (in.getRemaining() > 0 && !opposite.isEmpty()) {
            Map.Entry<Long, Deque<Order>> level = opposite.firstEntry();
            long levelPrice = level.getKey();

            if (in.type == OrderType.LIMIT && !crosses(in, levelPrice)) break;

            Deque<Order> queue = level.getValue();
            Order resting = queue.peekFirst();
            int qty = Math.min(in.getRemaining(), resting.getRemaining());

            Order buy = (in.side == Side.BUY) ? in : resting;
            Order sell = (in.side == Side.SELL) ? in : resting;
            trades.add(new Trade(buy, sell, levelPrice, qty));

            in.fill(qty);
            resting.fill(qty);

            if (resting.getRemaining() == 0) {
                queue.pollFirst();
                book.forget(resting);
                restingSymbol.remove(resting.id);
            }
            if (queue.isEmpty()) opposite.remove(levelPrice);
        }

        if (in.getRemaining() > 0) {
            if (in.type == OrderType.LIMIT) {
                book.add(in);                       // leftover waits in the book
                restingSymbol.put(in.id, in.symbol);
            } else {
                in.cancel();                        // market order: unfilled remainder is dropped
            }
        }

        tradeLog.addAll(trades);
        for (Trade t : trades)
            for (EngineListener l : listeners) l.onTrade(t);
        for (EngineListener l : listeners) l.onBookChanged(in.symbol);
        return trades;
    }

    /** Cancels a resting order by id. */
    public void cancel(long orderId) {
        String symbol = restingSymbol.remove(orderId);
        if (symbol == null || !books.get(symbol).cancel(orderId))
            throw new OrderNotFoundException("No resting order with id " + orderId);
        for (EngineListener l : listeners) l.onBookChanged(symbol);
    }

    private boolean crosses(Order in, long levelPrice) {
        return in.side == Side.BUY ? in.price >= levelPrice : in.price <= levelPrice;
    }

    public OrderBook getBook(String symbol) {
        return books.get(symbol.trim().toUpperCase());
    }

    /** Symbols that have (or have had) an order book, sorted alphabetically. */
    public List<String> getSymbols() {
        List<String> symbols = new ArrayList<>(books.keySet());
        Collections.sort(symbols);
        return symbols;
    }

    public List<Trade> getTradeLog() {
        return Collections.unmodifiableList(tradeLog);
    }
}