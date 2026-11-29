package com.exchange.web;

import com.exchange.engine.EngineListener;
import com.exchange.engine.MatchingEngine;
import com.exchange.engine.OrderBook;
import com.exchange.exception.InvalidOrderException;
import com.exchange.exception.OrderNotFoundException;
import com.exchange.io.TradeLogger;
import com.exchange.model.Order;
import com.exchange.model.OrderStatus;
import com.exchange.model.OrderType;
import com.exchange.model.Side;
import com.exchange.model.Trade;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Web dashboard for the matching engine. Uses only the JDK's built-in HTTP server.
 *
 *   GET  /                 dashboard page (web/index.html)
 *   GET  /api/state        order book, trades, orders and stats for one symbol
 *   POST /api/order        submit a LIMIT or MARKET order
 *   POST /api/cancel       cancel a resting order
 *   GET  /api/events       Server-Sent Events stream; sends a "tick" whenever a book changes
 *
 * The engine is single-threaded by design, so every engine call (and every read of its
 * state) happens while holding {@link #lock}.
 *
 * Run from the repository root:  java -cp out com.exchange.web.DashboardServer [port] [webDir]
 */
public class DashboardServer {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int BOOK_DEPTH = 12;
    private static final int RECENT_TRADES = 40;
    private static final int CHART_POINTS = 120;
    private static final int RECENT_ORDERS = 50;
    private static final int MAX_QTY = 10_000_000;
    private static final long MAX_PRICE = 10_000_000_000L; // paise

    private final Object lock = new Object();
    private final MatchingEngine engine = new MatchingEngine();
    private final TradeLogger logger = new TradeLogger("trades.csv");
    /** Every order submitted through the dashboard (newest 2000), so the UI can show status. */
    private final Map<Long, Order> orders = new LinkedHashMap<Long, Order>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Order> eldest) {
            return size() > 2000;
        }
    };

    private final List<OutputStream> sseClients = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dashboard-events");
        t.setDaemon(true);
        return t;
    });

    private final Path webRoot;
    private HttpServer server;

    public DashboardServer(Path webRoot) {
        this.webRoot = webRoot.toAbsolutePath().normalize();
        engine.addListener(new EngineListener() {
            @Override public void onTrade(Trade trade) { }
            @Override public void onBookChanged(String symbol) {
                scheduler.execute(() -> broadcast("data: tick\n\n"));
            }
        });
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        Path web = Paths.get(args.length > 1 ? args[1] : "web");
        new DashboardServer(web).start(port);
    }

    public void start(int port) throws IOException {
        // Loopback only: the engine has no authentication, so don't expose it to the network.
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        route("/api/state", "GET", ex -> {
            String symbol = query(ex).getOrDefault("symbol", "");
            sendJson(ex, 200, stateJson(symbol));
        });
        route("/api/order", "POST", this::handleOrder);
        route("/api/cancel", "POST", this::handleCancel);
        server.createContext("/api/events", this::handleEvents);
        route("/", "GET", this::handleStatic);

        scheduler.scheduleAtFixedRate(() -> broadcast(": ping\n\n"), 15, 15, TimeUnit.SECONDS);
        server.start();
        System.out.println("Dashboard running at http://localhost:" + port + "  (Ctrl+C to stop)");
        System.out.println("Serving page from " + webRoot);
    }

    // ------------------------------------------------------------------ handlers

    private void handleOrder(HttpExchange ex) throws IOException {
        Map<String, String> f = form(ex);

        String symbol = f.getOrDefault("symbol", "").trim().toUpperCase();
        if (!symbol.matches("[A-Z0-9&._-]{1,12}"))
            throw new HttpError(400, "Symbol must be 1-12 characters: letters, digits, & . _ -");
        Side side = parseEnum(Side.class, f.get("side"), "side");
        OrderType type = parseEnum(OrderType.class, f.get("type"), "order type");

        int qty = (int) parseNumber(f.get("qty"), "Quantity", 1, MAX_QTY);
        long price = 0;
        if (type == OrderType.LIMIT)
            price = parseNumber(f.get("price"), "Price", 1, MAX_PRICE);

        Order order;
        List<Trade> trades;
        synchronized (lock) {
            order = (type == OrderType.LIMIT) ? Order.limit(symbol, side, price, qty)
                                              : Order.market(symbol, side, qty);
            orders.put(order.id, order);
            trades = engine.submit(order);
            try {
                logger.log(trades);
            } catch (RuntimeException e) {
                System.err.println("Could not write trades.csv: " + e.getMessage());
            }
        }

        StringBuilder sb = new StringBuilder("{");
        sb.append("\"order\":").append(orderJson(order)).append(",\"trades\":[");
        for (int i = 0; i < trades.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(tradeJson(trades.get(i), null));
        }
        sb.append("]}");
        sendJson(ex, 200, sb.toString());
    }

    private void handleCancel(HttpExchange ex) throws IOException {
        long id = parseNumber(form(ex).get("id"), "Order id", 1, Long.MAX_VALUE);
        synchronized (lock) {
            engine.cancel(id); // throws OrderNotFoundException -> 404
        }
        sendJson(ex, 200, "{\"ok\":true,\"orderId\":" + id + "}");
    }

    private void handleEvents(HttpExchange ex) throws IOException {
        try {
            if (!ex.getRequestMethod().equals("GET")) throw new HttpError(405, "Method not allowed");
            checkOrigin(ex);
        } catch (HttpError e) {
            sendJson(ex, e.status, error(e.getMessage()));
            ex.close();
            return;
        }
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream");
        h.set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        os.write("retry: 2000\n: connected\n\n".getBytes(StandardCharsets.UTF_8));
        os.flush();
        sseClients.add(os); // stays open; closed when the browser disconnects
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        String p = ex.getRequestURI().getPath();
        if (p.equals("/")) p = "/index.html";
        Path file = webRoot.resolve(p.substring(1)).normalize();
        if (!file.startsWith(webRoot) || !Files.isRegularFile(file)) {
            if (p.equals("/index.html"))
                throw new HttpError(404, "Dashboard page not found in " + webRoot
                        + ". Start the server from the repository root or pass the web folder as the second argument.");
            throw new HttpError(404, "Not found");
        }
        byte[] body = Files.readAllBytes(file);
        ex.getResponseHeaders().set("Content-Type", contentType(file.getFileName().toString()));
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    // ------------------------------------------------------------------ state

    private String stateJson(String requested) {
        synchronized (lock) {
            List<String> symbols = engine.getSymbols();
            String symbol = requested == null ? "" : requested.trim().toUpperCase();
            if (symbol.isEmpty() && !symbols.isEmpty()) symbol = symbols.get(0);

            OrderBook book = symbol.isEmpty() ? null : engine.getBook(symbol);

            // One pass over the trade log: totals for this symbol plus a sliding window of the latest.
            Deque<Trade> window = new ArrayDeque<>();
            long volume = 0;
            double notional = 0;
            int count = 0;
            for (Trade t : engine.getTradeLog()) {
                if (!t.getSymbol().equals(symbol)) continue;
                volume += t.getQuantity();
                notional += (double) t.getPrice() * t.getQuantity();
                count++;
                window.addLast(t);
                if (window.size() > CHART_POINTS) window.pollFirst();
            }
            Trade last = window.peekLast();

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"symbol\":").append(q(symbol));
            sb.append(",\"symbols\":[");
            for (int i = 0; i < symbols.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(q(symbols.get(i)));
            }
            sb.append("],\"bids\":").append(levelsJson(book == null ? null : book.bidLevels(BOOK_DEPTH)));
            sb.append(",\"asks\":").append(levelsJson(book == null ? null : book.askLevels(BOOK_DEPTH)));
            sb.append(",\"bestBid\":").append(book == null ? null : book.bestBid());
            sb.append(",\"bestAsk\":").append(book == null ? null : book.bestAsk());
            sb.append(",\"last\":").append(last == null ? "null" : String.valueOf(last.getPrice()));
            sb.append(",\"volume\":").append(volume);
            sb.append(",\"tradeCount\":").append(count);
            sb.append(",\"vwap\":").append(volume == 0 ? "null" : String.valueOf(Math.round(notional / volume)));

            // Chart prices, oldest first
            sb.append(",\"chart\":[");
            boolean first = true;
            for (Trade t : window) {
                if (!first) sb.append(',');
                sb.append(t.getPrice());
                first = false;
            }

            // Recent trades, newest first
            sb.append("],\"trades\":[");
            List<Trade> recent = new ArrayList<>(window);
            first = true;
            for (int i = recent.size() - 1; i >= 0 && recent.size() - i <= RECENT_TRADES; i--) {
                if (!first) sb.append(',');
                sb.append(tradeJson(recent.get(i), TIME));
                first = false;
            }

            // Recent orders for this symbol, newest first
            sb.append("],\"orders\":[");
            List<Order> all = new ArrayList<>(orders.values());
            first = true;
            int shown = 0;
            for (int i = all.size() - 1; i >= 0 && shown < RECENT_ORDERS; i--) {
                Order o = all.get(i);
                if (!o.symbol.equals(symbol)) continue;
                if (!first) sb.append(',');
                sb.append(orderJson(o));
                first = false;
                shown++;
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    private static String levelsJson(List<OrderBook.Level> levels) {
        StringBuilder sb = new StringBuilder("[");
        if (levels != null) {
            for (int i = 0; i < levels.size(); i++) {
                OrderBook.Level l = levels.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"price\":").append(l.price)
                  .append(",\"qty\":").append(l.quantity)
                  .append(",\"orders\":").append(l.orders).append('}');
            }
        }
        return sb.append(']').toString();
    }

    private static String orderJson(Order o) {
        return "{\"id\":" + o.id
                + ",\"symbol\":" + q(o.symbol)
                + ",\"side\":" + q(o.side.name())
                + ",\"type\":" + q(o.type.name())
                + ",\"price\":" + o.price
                + ",\"qty\":" + o.quantity
                + ",\"remaining\":" + o.getRemaining()
                + ",\"status\":" + q(o.getStatus().name()) + "}";
    }

    /** Resting orders always have a lower id than the order that hit them, so the higher id is the aggressor. */
    private static String tradeJson(Trade t, DateTimeFormatter timeFmt) {
        String aggressor = t.getBuyOrderId() > t.getSellOrderId() ? "BUY" : "SELL";
        return "{\"id\":" + t.getTradeId()
                + ",\"time\":" + (timeFmt == null ? "null" : q(t.getTimestamp().format(timeFmt)))
                + ",\"symbol\":" + q(t.getSymbol())
                + ",\"price\":" + t.getPrice()
                + ",\"qty\":" + t.getQuantity()
                + ",\"buyOrderId\":" + t.getBuyOrderId()
                + ",\"sellOrderId\":" + t.getSellOrderId()
                + ",\"aggressor\":" + q(aggressor) + "}";
    }

    // ------------------------------------------------------------------ plumbing

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange ex) throws Exception;
    }

    private static final class HttpError extends RuntimeException {
        final int status;
        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private void route(String path, String method, Handler h) {
        server.createContext(path, ex -> {
            try {
                if (!ex.getRequestMethod().equals(method)) throw new HttpError(405, "Method not allowed");
                checkOrigin(ex);
                h.handle(ex);
            } catch (HttpError e) {
                sendJson(ex, e.status, error(e.getMessage()));
            } catch (OrderNotFoundException e) {
                sendJson(ex, 404, error(e.getMessage()));
            } catch (InvalidOrderException | IllegalArgumentException e) {
                sendJson(ex, 400, error(e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                sendJson(ex, 500, error("Internal error"));
            } finally {
                ex.close();
            }
        });
    }

    /** Blocks DNS-rebinding and cross-site requests: only same-origin requests to localhost are served. */
    private void checkOrigin(HttpExchange ex) {
        String host = ex.getRequestHeaders().getFirst("Host");
        String h = host == null ? "" : host.toLowerCase();
        boolean local = h.equals("localhost") || h.startsWith("localhost:")
                || h.equals("127.0.0.1") || h.startsWith("127.0.0.1:")
                || h.startsWith("[::1]");
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (!local || (origin != null && !origin.equalsIgnoreCase("http://" + host)))
            throw new HttpError(403, "Forbidden");
    }

    private void broadcast(String frame) {
        byte[] bytes = frame.getBytes(StandardCharsets.UTF_8);
        for (OutputStream os : sseClients) {
            try {
                os.write(bytes);
                os.flush();
            } catch (IOException e) {
                sseClients.remove(os);
                try { os.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static Map<String, String> form(HttpExchange ex) throws IOException {
        byte[] body = ex.getRequestBody().readNBytes(8192);
        return parsePairs(new String(body, StandardCharsets.UTF_8));
    }

    private static Map<String, String> query(HttpExchange ex) {
        String raw = ex.getRequestURI().getRawQuery();
        return parsePairs(raw == null ? "" : raw);
    }

    private static Map<String, String> parsePairs(String s) {
        Map<String, String> m = new HashMap<>();
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            int i = pair.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? pair : pair.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }

    private static long parseNumber(String v, String name, long min, long max) {
        try {
            long n = Long.parseLong(v.trim());
            if (n < min || n > max) throw new NumberFormatException();
            return n;
        } catch (RuntimeException e) {
            throw new HttpError(400, name + " must be a whole number between " + min + " and " + max);
        }
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String v, String name) {
        try {
            return Enum.valueOf(type, v.trim().toUpperCase());
        } catch (RuntimeException e) {
            throw new HttpError(400, "Invalid " + name);
        }
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private static String error(String message) {
        return "{\"error\":" + q(message) + "}";
    }

    private static String contentType(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".html")) return "text/html; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    /** JSON string literal. */
    private static String q(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }
}
