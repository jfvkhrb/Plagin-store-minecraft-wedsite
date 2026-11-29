package com.example.vaultstore;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class VaultStorePlugin extends JavaPlugin {
    private Economy economy;
    private HttpServer server;
    private final Object purchaseLock = new Object();
    private final Map<String, String> completedOrders = new LinkedHashMap<>();
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final Pattern KEY = Pattern.compile("^[a-z0-9-]{1,64}$");
    private static final Pattern ORDER = Pattern.compile("^[A-Za-z0-9-]{12,80}$");

    @Override public void onEnable() {
        saveDefaultConfig();
        loadOrders();
        if (!setupEconomy()) {
            getLogger().severe("No Vault Economy provider found. Install Vault and an Economy plugin. API will not start.");
            return;
        }
        if (getConfig().getBoolean("api.enabled", true)) startApi();
        getLogger().info("VaultStore enabled. Currency: " + getConfig().getString("currency.name", "Coins"));
    }

    @Override public void onDisable() {
        if (server != null) { server.stop(1); server = null; }
    }

    private boolean setupEconomy() {
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> registration = getServer().getServicesManager().getRegistration(Economy.class);
        if (registration == null) return false;
        economy = registration.getProvider();
        return economy != null;
    }

    private void startApi() {
        String host = getConfig().getString("api.host", "127.0.0.1");
        int port = getConfig().getInt("api.port", 8765);
        String token = getConfig().getString("api.token", "");
        if (token.length() < 32 || token.startsWith("CHANGE_ME")) {
            getLogger().severe("Set api.token to a random secret of at least 32 characters in plugins/VaultStore/config.yml");
            return;
        }
        try {
            server = HttpServer.create(new InetSocketAddress(host, port), 32);
            server.setExecutor(Executors.newFixedThreadPool(4, r -> { Thread t = new Thread(r, "VaultStore-HTTP"); t.setDaemon(true); return t; }));
            server.createContext("/catalog", ex -> handle(ex, token, "GET", this::catalog));
            server.createContext("/ranks", ex -> handle(ex, token, "GET", this::ranks));
            server.createContext("/balance", ex -> handle(ex, token, "POST", this::balance));
            server.createContext("/purchase", ex -> handle(ex, token, "POST", this::purchase));
            server.start();
            getLogger().info("VaultStore API listening on " + host + ":" + port + " (put HTTPS reverse proxy in front)");
        } catch (IOException e) { getLogger().severe("Could not start VaultStore API: " + e.getMessage()); }
    }

    @FunctionalInterface private interface Endpoint { Response run(HttpExchange ex, String body) throws Exception; }
    private record Response(int status, String json) {}

    private void handle(HttpExchange ex, String token, String method, Endpoint endpoint) throws IOException {
        try {
            if (!ex.getRequestMethod().equalsIgnoreCase(method)) { send(ex, 405, error("Method not allowed")); return; }
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String expected = "Bearer " + token;
            if (auth == null || !MessageDigest.isEqual(auth.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) { send(ex, 401, error("Unauthorized")); return; }
            String body = "";
            if (method.equals("POST")) {
                int max = getConfig().getInt("api.max-body-bytes", 8192);
                try (InputStream in = ex.getRequestBody()) {
                    byte[] bytes = in.readNBytes(max + 1);
                    if (bytes.length > max) { send(ex, 413, error("Request too large")); return; }
                    body = new String(bytes, StandardCharsets.UTF_8);
                }
            }
            Response response = endpoint.run(ex, body);
            send(ex, response.status(), response.json());
        } catch (Exception e) {
            getLogger().warning("API request failed: " + e.getMessage());
            send(ex, 500, error("Internal server error"));
        } finally { ex.close(); }
    }

    private Response catalog(HttpExchange ex, String body) { return buildCatalog(List.of("rank", "coins", "keys", "kits")); }
    private Response ranks(HttpExchange ex, String body) { return buildCatalog(List.of("rank")); }

    private Response buildCatalog(List<String> types) {
        List<String> items = new ArrayList<>();
        for (String type : types) {
            var section = getConfig().getConfigurationSection("products." + type);
            if (section == null) continue;
            for (String key : section.getKeys(false)) {
                String path = "products." + type + "." + key;
                if (!getConfig().isSet(path + ".price")) continue;
                String name = getConfig().getString(path + ".name", key);
                double price = getConfig().getDouble(path + ".price", -1);
                if (price < 0 || !Double.isFinite(price)) continue;
                items.add("{\"type\":" + q(type) + ",\"key\":" + q(key) + ",\"name\":" + q(name) + ",\"price\":" + price + ",\"description\":" + q(getConfig().getString(path + ".description", "")) + "}");
            }
        }
        return new Response(200, "{\"success\":true,\"items\":[" + String.join(",", items) + "]}");
    }

    private Response balance(HttpExchange ex, String body) throws Exception {
        String username = jsonString(body, "username");
        if (username == null || !USERNAME.matcher(username).matches()) return new Response(400, error("Invalid Minecraft username"));
        String[] result = callMain(() -> {
            double amount = economy.getBalance(Bukkit.getOfflinePlayer(username));
            return new String[] { Double.toString(amount), economy.format(amount) };
        });
        return new Response(200, "{\"success\":true,\"balance\":" + result[0] + ",\"formattedBalance\":" + q(result[1]) + "}");
    }

    private Response purchase(HttpExchange ex, String body) throws Exception {
        String username = jsonString(body, "username");
        String type = jsonString(body, "itemType");
        String key = jsonString(body, "itemKey");
        String orderId = jsonString(body, "orderId");
        int quantity = jsonInt(body, "quantity", 1);
        if (username == null || !USERNAME.matcher(username).matches() || type == null || !List.of("rank", "coins", "keys", "kits").contains(type) || key == null || !KEY.matcher(key).matches() || orderId == null || !ORDER.matcher(orderId).matches() || quantity < 1 || quantity > 10 || ("rank".equals(type) && quantity != 1))
            return new Response(400, error("Invalid purchase details"));
        String path = "products." + type + "." + key;
        if (!getConfig().isConfigurationSection(path)) return new Response(404, error("Product not found"));
        double unitPrice = getConfig().getDouble(path + ".price", -1);
        if (!Double.isFinite(unitPrice) || unitPrice < 0) return new Response(400, error("Invalid product price"));
        double total = unitPrice * quantity;
        if (!Double.isFinite(total)) return new Response(400, error("Invalid total"));

        synchronized (purchaseLock) {
            if (completedOrders.containsKey(orderId)) return new Response(200, "{\"success\":true,\"duplicate\":true,\"message\":\"Order already completed\",\"orderId\":" + q(orderId) + "}");
            OfflinePlayer player = callMain(() -> Bukkit.getOfflinePlayer(username));
            double balance = callMain(() -> economy.getBalance(player));
            if (balance + 1.0e-8 < total) return new Response(402, "{\"success\":false,\"error\":\"Not enough Coins\",\"balance\":" + balance + ",\"required\":" + total + "}");
            EconomyResponse withdrawal = callMain(() -> economy.withdrawPlayer(player, total));
            if (withdrawal == null || !withdrawal.transactionSuccess()) return new Response(409, error("Vault withdrawal failed"));

            boolean delivered = callMain(() -> deliver(path, username, quantity));
            if (!delivered) {
                callMain(() -> economy.depositPlayer(player, total));
                return new Response(500, error("Delivery failed; Coins were refunded. Please contact server staff if the item was partially delivered."));
            }
            completedOrders.put(orderId, username + "|" + type + "|" + key + "|" + total);
            saveOrders();
            String[] newBalance = callMain(() -> {
                double amount = economy.getBalance(player);
                return new String[] { Double.toString(amount), economy.format(amount) };
            });
            return new Response(200, "{\"success\":true,\"orderId\":" + q(orderId) + ",\"message\":\"Purchase successful\",\"charged\":" + total + ",\"balance\":" + newBalance[0] + ",\"formattedBalance\":" + q(newBalance[1]) + "}");
        }
    }

    private boolean deliver(String path, String username, int quantity) {
        List<String> commands = getConfig().getStringList(path + ".commands");
        if (commands.isEmpty()) return false;
        ConsoleCommandSender console = Bukkit.getConsoleSender();
        for (int purchase = 0; purchase < quantity; purchase++) {
            for (String raw : commands) {
                String command = raw.replace("{player}", username).trim();
                if (command.startsWith("/")) command = command.substring(1);
                if (command.isBlank() || !Bukkit.dispatchCommand(console, command)) return false;
            }
        }
        return true;
    }

    private <T> T callMain(java.util.concurrent.Callable<T> callable) throws Exception {
        if (Bukkit.isPrimaryThread()) return callable.call();
        CompletableFuture<T> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTask(this, () -> { try { future.complete(callable.call()); } catch (Throwable t) { future.completeExceptionally(t); } });
        return future.get(12, TimeUnit.SECONDS);
    }

    private void loadOrders() {
        var yaml = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(new java.io.File(getDataFolder(), "orders.yml"));
        var section = yaml.getConfigurationSection("completed");
        if (section != null) for (String id : section.getKeys(false)) completedOrders.put(id, section.getString(id, ""));
    }
    private void saveOrders() {
        var yaml = new org.bukkit.configuration.file.YamlConfiguration();
        completedOrders.forEach((id, value) -> yaml.set("completed." + id, value));
        try { yaml.save(new java.io.File(getDataFolder(), "orders.yml")); }
        catch (IOException e) { getLogger().severe("Could not persist order IDs: " + e.getMessage()); }
    }

    private static String jsonString(String json, String key) {
        Matcher m = Pattern.compile("\\\"" + Pattern.quote(key) + "\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"").matcher(json);
        if (!m.find()) return null;
        return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
    }
    private static int jsonInt(String json, String key, int fallback) {
        Matcher m = Pattern.compile("\\\"" + Pattern.quote(key) + "\\\"\\s*:\\s*(-?\\d+)").matcher(json);
        if (!m.find()) return fallback;
        try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException e) { return fallback; }
    }
    private static String q(String value) {
        if (value == null) return "\"\"";
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) { switch (c) { case '\\' -> out.append("\\\\"); case '"' -> out.append("\\\""); case '\n' -> out.append("\\n"); case '\r' -> out.append("\\r"); case '\t' -> out.append("\\t"); default -> { if (c < 0x20) out.append(String.format("\\u%04x", (int)c)); else out.append(c); } } }
        return out.append('"').toString();
    }
    private static String error(String message) { return "{\"success\":false,\"error\":" + q(message) + "}"; }
    private static void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
    }
}
