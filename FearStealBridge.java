package dev.fearsteal.bridge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

public final class FearStealBridge extends JavaPlugin implements Listener {
    private HttpServer http;
    private YamlConfiguration players;
    private Path playersFile;
    private String apiToken;
    private String corsOrigin;
    private volatile int cachedOnlineCount;
    private String cachedMotd;
    private String cachedVersion;
    private int cachedMaxPlayers;
    private String cachedIcon = "";

    @Override public void onEnable() {
        // Initialize persistent state before any operation that can fail. Bukkit may
        // invoke onDisable after a partially failed onEnable, so shutdown must be safe.
        playersFile = getDataFolder().toPath().resolve("players.yml");
        players = new YamlConfiguration();
        try {
        saveDefaultConfig();
        apiToken = getConfig().getString("api.token", "CHANGE_THIS_LONG_RANDOM_TOKEN");
        corsOrigin = getConfig().getString("api.cors-origin", "https://fearsteal.fun");
        cachedOnlineCount = Bukkit.getOnlinePlayers().size();
        cachedMotd = Bukkit.getMotd();
        cachedVersion = Bukkit.getMinecraftVersion();
        cachedMaxPlayers = Bukkit.getMaxPlayers();
        try { Path iconPath = getServer().getWorldContainer().toPath().resolve("server-icon.png"); if (Files.exists(iconPath)) cachedIcon = "data:image/png;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(iconPath)); } catch (Exception ignored) {}
        loadPlayers();
        Bukkit.getPluginManager().registerEvents(this, this);
        Command fsCommand = getCommand("fsbridge");
        if (fsCommand == null) {
            throw new IllegalStateException("Command 'fsbridge' is missing from plugin.yml");
        }
        fsCommand.setExecutor(this);
        for (Player p : Bukkit.getOnlinePlayers()) touchPlayer(p.getUniqueId(), p.getName(), true);
        savePlayers();
        startHttp();
        getLogger().info("FearSteal Bridge enabled. API port: " + getConfig().getInt("api.port", 8765));
        } catch (Exception ex) {
            getLogger().severe("FearStealBridge failed during startup: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            ex.printStackTrace();
            Bukkit.getPluginManager().disablePlugin(this);
        }
    }

    @Override public void onDisable() {
        if (http != null) {
            try { http.stop(1); } catch (Exception ex) { getLogger().warning("Error stopping API: " + ex.getMessage()); }
            http = null;
        }
        // onDisable can run after an incomplete onEnable; never dereference
        // persistence fields unless they were successfully initialized.
        if (players == null || playersFile == null) {
            getLogger().warning("Skipping player save because player storage was not initialized.");
            return;
        }
        try {
            for (Player p : Bukkit.getOnlinePlayers()) touchPlayer(p.getUniqueId(), p.getName(), false);
            savePlayers();
        } catch (Exception ex) {
            getLogger().severe("Could not safely shut down FearStealBridge: " + ex.getMessage());
        }
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        touchPlayer(e.getPlayer().getUniqueId(), e.getPlayer().getName(), true);
        cachedOnlineCount = Bukkit.getOnlinePlayers().size();
        savePlayers();
    }
    @EventHandler public void onQuit(PlayerQuitEvent e) {
        touchPlayer(e.getPlayer().getUniqueId(), e.getPlayer().getName(), false);
        cachedOnlineCount = Math.max(0, Bukkit.getOnlinePlayers().size() - 1);
        savePlayers();
    }

    private synchronized void loadPlayers() {
        try {
            Files.createDirectories(getDataFolder().toPath());
            if (playersFile == null) playersFile = getDataFolder().toPath().resolve("players.yml");
            players = YamlConfiguration.loadConfiguration(playersFile.toFile());
        } catch (IOException ex) {
            throw new IllegalStateException("Could not initialize players.yml", ex);
        }
    }
    private synchronized void savePlayers() {
        if (players == null || playersFile == null) {
            getLogger().warning("Skipping save: player storage is not initialized.");
            return;
        }
        try { Files.createDirectories(playersFile.getParent()); players.save(playersFile.toFile()); }
        catch (IOException ex) { getLogger().severe("Could not save players.yml: " + ex.getMessage()); }
    }
    private synchronized void touchPlayer(UUID uuid, String name, boolean online) {
        String k = uuid.toString();
        players.set("players." + k + ".uuid", k);
        players.set("players." + k + ".username", name);
        if (players.getLong("players." + k + ".firstSeen", 0L) == 0L) players.set("players." + k + ".firstSeen", Instant.now().toEpochMilli());
        players.set("players." + k + ".lastSeen", Instant.now().toEpochMilli());
        players.set("players." + k + ".online", online);
        if (!players.contains("players." + k + ".coins")) players.set("players." + k + ".coins", 0L);
        if (!players.contains("players." + k + ".purchases")) players.set("players." + k + ".purchases", 0);
    }

    private void startHttp() {
        try {
            String host = getConfig().getString("api.bind", "127.0.0.1");
            int port = getConfig().getInt("api.port", 8765);
            http = HttpServer.create(new InetSocketAddress(host, port), 0);
            http.createContext("/api/v1/health", x -> respond(x, 200, "{\"ok\":true,\"plugin\":\"FearStealBridge\",\"version\":\"1.0.0\"}"));
            http.createContext("/api/v1/server", x -> { if (authorized(x)) respond(x, 200, serverJson()); });
            http.createContext("/api/v1/players", x -> { if (authorized(x)) respond(x, 200, playersJson()); });
            http.createContext("/api/v1/leaderboard", x -> { if (authorized(x)) respond(x, 200, leaderboardJson()); });
            http.createContext("/api/v1/player/", x -> { if (authorized(x)) respond(x, 200, playerJson(x.getRequestURI().getPath().substring("/api/v1/player/".length()))); });
            http.setExecutor(Executors.newFixedThreadPool(2));
            http.start();
        } catch (IOException ex) { getLogger().severe("Could not start API server: " + ex.getMessage()); }
    }

    private boolean authorized(HttpExchange x) throws IOException {
        cors(x);
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { x.sendResponseHeaders(204, -1); return false; }
        if (!"GET".equalsIgnoreCase(x.getRequestMethod())) { respond(x, 405, "{\"error\":\"method_not_allowed\"}"); return false; }
        String expected = apiToken;
        String supplied = x.getRequestHeaders().getFirst("X-FS-Token");
        if (expected == null || expected.length() < 24 || expected.equals("CHANGE_THIS_LONG_RANDOM_TOKEN") || !expected.equals(supplied)) {
            respond(x, 401, "{\"error\":\"unauthorized\"}"); return false;
        }
        return true;
    }
    private void cors(HttpExchange x) {
        String origin = corsOrigin;
        x.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
        x.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, X-FS-Token");
        x.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, OPTIONS");
        x.getResponseHeaders().set("Vary", "Origin");
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
    }
    private void respond(HttpExchange x, int code, String body) throws IOException {
        cors(x); byte[] b = body.getBytes(StandardCharsets.UTF_8); x.sendResponseHeaders(code, b.length);
        try (var out = x.getResponseBody()) { out.write(b); }
    }
    private String serverJson() {
        return "{\"online\":true,\"motd\":" + q(cachedMotd) + ",\"version\":" + q(cachedVersion) + ",\"playersOnline\":" + cachedOnlineCount + ",\"maxPlayers\":" + cachedMaxPlayers + ",\"icon\":" + q(cachedIcon) + "}";
    }
    private synchronized String playersJson() {
        List<String> rows = new ArrayList<>(); ConfigurationSection s = players.getConfigurationSection("players");
        if (s != null) for (String id : s.getKeys(false)) rows.add(playerObject(id));
        return "{\"players\":[" + String.join(",", rows) + "],\"count\":" + rows.size() + "}";
    }
    private synchronized String playerJson(String id) {
        try { UUID.fromString(id); } catch (Exception e) { return "{\"error\":\"invalid_uuid\"}"; }
        if (!players.contains("players." + id)) return "{\"error\":\"not_found\"}";
        return playerObject(id);
    }
    private String playerObject(String id) {
        String p = "players." + id;
        return "{\"uuid\":" + q(id) + ",\"username\":" + q(players.getString(p + ".username", "Unknown")) +
            ",\"online\":" + players.getBoolean(p + ".online") + ",\"firstSeen\":" + players.getLong(p + ".firstSeen") +
            ",\"lastSeen\":" + players.getLong(p + ".lastSeen") + ",\"coins\":" + players.getLong(p + ".coins") +
            ",\"purchases\":" + players.getInt(p + ".purchases") + "}";
    }
    private synchronized String leaderboardJson() {
        List<Map.Entry<String, Object>> ids = new ArrayList<>(); ConfigurationSection s = players.getConfigurationSection("players");
        if (s != null) for (String id : s.getKeys(false)) ids.add(Map.entry(id, players.getLong("players." + id + ".coins")));
        ids.sort((a,b) -> Long.compare((Long)b.getValue(), (Long)a.getValue()));
        List<String> coins = new ArrayList<>(), purchases = new ArrayList<>();
        for (String id : s == null ? List.<String>of() : s.getKeys(false)) purchases.add(id);
        purchases.sort(Comparator.comparingInt((String id) -> players.getInt("players." + id + ".purchases")).reversed());
        for (var e : ids) coins.add(playerObject(e.getKey()));
        List<String> purchaseRows = new ArrayList<>(); for (String id : purchases) purchaseRows.add(playerObject(id));
        return "{\"topCoins\":[" + String.join(",", coins) + "],\"topPurchases\":[" + String.join(",", purchaseRows) + "]}";
    }
    private String q(String v) {
        if (v == null) return "null";
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sender.sendMessage("§6FearSteal Bridge commands: /fsbridge reload | setcoins <player> <amount> | addcoins <player> <amount> | addpurchase <player>"); return true;
        }
        if (!sender.hasPermission("fearstealbridge.admin")) { sender.sendMessage("§cNo permission."); return true; }
        if (args[0].equalsIgnoreCase("reload")) { reloadConfig(); sender.sendMessage("§aConfig reloaded. Restart server to apply API bind/port changes."); return true; }
        if (args.length >= 3 && (args[0].equalsIgnoreCase("setcoins") || args[0].equalsIgnoreCase("addcoins"))) {
            OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]); long amount;
            try { amount = Long.parseLong(args[2]); if (amount < 0) throw new NumberFormatException(); } catch (NumberFormatException e) { sender.sendMessage("§cAmount must be a positive whole number."); return true; }
            String id = target.getUniqueId().toString(); String name = target.getName() == null ? args[1] : target.getName(); touchPlayer(target.getUniqueId(), name, target.isOnline());
            long value = args[0].equalsIgnoreCase("setcoins") ? amount : players.getLong("players." + id + ".coins") + amount;
            players.set("players." + id + ".coins", value); savePlayers(); sender.sendMessage("§a" + name + " now has " + value + " coins."); return true;
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("addpurchase")) {
            OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]); String id = target.getUniqueId().toString();
            touchPlayer(target.getUniqueId(), target.getName() == null ? args[1] : target.getName(), target.isOnline());
            players.set("players." + id + ".purchases", players.getInt("players." + id + ".purchases") + 1); savePlayers(); sender.sendMessage("§aPurchase count updated."); return true;
        }
        sender.sendMessage("§cInvalid command. Use /fsbridge help"); return true;
    }
}
