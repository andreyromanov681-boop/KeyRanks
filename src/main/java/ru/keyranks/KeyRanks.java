package ru.keyranks;

import net.kyori.adventure.text.minimessage.MiniMessage;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.node.types.InheritanceNode;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class KeyRanks extends JavaPlugin implements CommandExecutor, TabCompleter {
    private final MiniMessage mini = MiniMessage.miniMessage();
    private File keysFile, blacklistFile, logFile;
    private YamlConfiguration data, blacklist;
    private LuckPerms luckPerms;
    private BukkitTask expiryTask;
    private final Map<UUID, Deque<Long>> attempts = new ConcurrentHashMap<>();

    @Override public void onEnable() {
        saveDefaultConfig();
        File dir = getDataFolder();
        if (!dir.exists() && !dir.mkdirs()) getLogger().severe("Cannot create plugin directory.");
        keysFile = new File(dir, "keys.yml");
        blacklistFile = new File(dir, "blacklist.yml");
        File logs = new File(dir, "logs");
        if (!logs.exists()) logs.mkdirs();
        logFile = new File(logs, "keyranks.log");
        loadStores();

        RegisteredServiceProvider<LuckPerms> provider = getServer().getServicesManager().getRegistration(LuckPerms.class);
        if (provider != null) luckPerms = provider.getProvider();
        if (luckPerms == null) getLogger().severe("LuckPerms not found. Rank activation is disabled until LuckPerms is installed.");

        PluginCommand key = getCommand("key");
        if (key == null) throw new IllegalStateException("Command 'key' is missing from plugin.yml");
        key.setExecutor(this);
        key.setTabCompleter(this);
        expiryTask = Bukkit.getScheduler().runTaskTimer(this, this::expire, 1200L, 1200L);
        log("PLUGIN", "Enabled");
    }

    @Override public void onDisable() {
        if (expiryTask != null) expiryTask.cancel();
        saveStores();
    }

    private void loadStores() {
        try {
            if (!keysFile.exists()) keysFile.createNewFile();
            if (!blacklistFile.exists()) blacklistFile.createNewFile();
        } catch (IOException ex) { throw new IllegalStateException("Cannot create data files", ex); }
        data = YamlConfiguration.loadConfiguration(keysFile);
        blacklist = YamlConfiguration.loadConfiguration(blacklistFile);
    }

    private void saveStores() {
        try { data.save(keysFile); blacklist.save(blacklistFile); }
        catch (IOException ex) { getLogger().severe("Could not save data: " + ex.getMessage()); }
    }

    private void tell(CommandSender sender, String message) {
        sender.sendMessage(mini.deserialize(getConfig().getString("messages.prefix", "<gold>[KeyRanks]</gold> ") + message));
    }

    private boolean require(CommandSender sender, String permission) {
        if (sender.hasPermission(permission)) return true;
        tell(sender, getConfig().getString("messages.no-permission", "<red>Недостаточно прав.</red>"));
        return false;
    }

    private void log(String action, String detail) {
        String line = Instant.now() + " [" + action + "] " + detail;
        getLogger().info(line);
        try { Files.writeString(logFile.toPath(), line + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (IOException ex) { getLogger().warning("Log write failed: " + ex.getMessage()); }
        String webhook = getConfig().getString("discord-webhook", "");
        if (webhook != null && !webhook.isBlank()) {
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                try {
                    String payload = "{\"content\":\"" + line.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\"}";
                    HttpRequest request = HttpRequest.newBuilder(URI.create(webhook))
                            .header("Content-Type", "application/json")
                            .timeout(java.time.Duration.ofSeconds(5))
                            .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
                    HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding());
                } catch (Exception ex) { getLogger().warning("Discord webhook failed: " + ex.getMessage()); }
            });
        }
    }

    private long parseDuration(String input, long fallback) {
        if (input == null || input.isBlank()) return fallback;
        if (input.equals("-1")) return -1L;
        try {
            long amount = Long.parseLong(input.substring(0, input.length() - 1));
            if (amount < 0) return fallback;
            return switch (input.substring(input.length() - 1).toLowerCase(Locale.ROOT)) {
                case "d" -> Math.multiplyExact(amount, 86_400_000L);
                case "h" -> Math.multiplyExact(amount, 3_600_000L);
                case "m" -> Math.multiplyExact(amount, 60_000L);
                default -> fallback;
            };
        } catch (RuntimeException ex) { return fallback; }
    }

    private long toExpiry(String input, String fallback) {
        long duration = parseDuration(input, parseDuration(fallback, -1L));
        return duration < 0 ? -1L : System.currentTimeMillis() + duration;
    }

    private boolean isActive(long until) { return until == -1L || until > System.currentTimeMillis(); }
    private UUID uuid(String name) { return Bukkit.getOfflinePlayer(name).getUniqueId(); }
    private String playerName(UUID id) {
        OfflinePlayer player = Bukkit.getOfflinePlayer(id);
        return player.getName() == null ? id.toString() : player.getName();
    }
    private String groupFor(String rank) { return getConfig().getString("ranks." + rank + ".group"); }
    private String displayFor(String rank) { return getConfig().getString("ranks." + rank + ".display", rank); }

    private void changeGroup(UUID uuid, String group, boolean add) {
        if (luckPerms == null || group == null || group.isBlank()) return;
        luckPerms.getUserManager().loadUser(uuid).thenAccept(user -> {
            if (add) user.data().add(InheritanceNode.builder(group).build());
            else user.data().remove(InheritanceNode.builder(group).build());
            luckPerms.getUserManager().saveUser(user);
        }).exceptionally(error -> {
            getLogger().severe("LuckPerms update failed for " + uuid + ": " + error.getMessage());
            return null;
        });
    }

    private boolean isBlacklisted(UUID uuid) {
        String path = uuid.toString();
        if (!blacklist.contains(path + ".until")) return false;
        long until = blacklist.getLong(path + ".until", -1L);
        if (!isActive(until)) {
            blacklist.set(path, null);
            saveStores();
            log("BLACKLIST_EXPIRE", playerName(uuid));
            return false;
        }
        return true;
    }

    private void expire() {
        long now = System.currentTimeMillis();
        ConfigurationSection players = data.getConfigurationSection("players");
        if (players != null) {
            for (String id : new HashSet<>(players.getKeys(false))) {
                String path = "players." + id;
                long until = data.getLong(path + ".until", -1L);
                if (until != -1L && until <= now) {
                    changeGroup(UUID.fromString(id), data.getString(path + ".group"), false);
                    data.set(path, null);
                    log("RANK_EXPIRE", id);
                }
            }
        }
        for (String id : new HashSet<>(blacklist.getKeys(false))) {
            long until = blacklist.getLong(id + ".until", -1L);
            if (until != -1L && until <= now) {
                blacklist.set(id, null);
                Player online = Bukkit.getPlayer(UUID.fromString(id));
                if (online != null) tell(online, "<green>Срок нахождения в чёрном списке истёк.</green>");
                log("BLACKLIST_EXPIRE", id);
            }
        }
        saveStores();
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            if (!require(sender, "key.curator")) return true;
            tell(sender, "<yellow>/key add <ник> <ключ> <ранг> [7d|30d|12h|-1]</yellow>");
            tell(sender, "<yellow>/key <ключ> | /key redeem <ключ> | /key off</yellow>");
            tell(sender, "<yellow>/key remove <ник> | /key list | /key history <ник> | /key reload</yellow>");
            tell(sender, "<yellow>/key blacklist add/remove/list/check ...</yellow>");
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        Set<String> known = Set.of("add", "redeem", "off", "remove", "list", "history", "reload", "blacklist");
        if (!known.contains(sub)) return redeem(sender, args[0]);
        switch (sub) {
            case "add" -> {
                if (!require(sender, "key.admin")) return true;
                if (args.length < 4) { tell(sender, "<red>Использование: /key add <ник> <ключ> <ранг> [время]</red>"); return true; }
                String group = groupFor(args[3]);
                if (group == null) { tell(sender, "<red>Неизвестный ранг из config.yml.</red>"); return true; }
                String keyId = args[2].toLowerCase(Locale.ROOT);
                String path = "issued." + keyId;
                if (data.contains(path)) { tell(sender, "<red>Такой ключ уже существует.</red>"); return true; }
                UUID target = uuid(args[1]);
                long until = toExpiry(args.length > 4 ? args[4] : null, getConfig().getString("default-time", "-1"));
                data.set(path + ".owner", target.toString());
                data.set(path + ".rank", args[3]);
                data.set(path + ".group", group);
                data.set(path + ".until", until);
                data.set(path + ".uses", 0);
                data.set(path + ".max-uses", Math.max(1, getConfig().getInt("max-uses", 1)));
                data.set(path + ".created", System.currentTimeMillis());
                saveStores();
                tell(sender, "<green>Ключ выдан игроку " + args[1] + ".</green>");
                log("KEY_ADD", sender.getName() + " -> " + args[1] + " key=" + keyId + " rank=" + args[3]);
                return true;
            }
            case "redeem" -> { if (args.length < 2) tell(sender, "<red>Использование: /key redeem <ключ></red>"); else redeem(sender, args[1]); return true; }
            case "off" -> {
                if (!require(sender, "key.use")) return true;
                if (!(sender instanceof Player player)) { tell(sender, "<red>Команда доступна только игроку.</red>"); return true; }
                String path = "players." + player.getUniqueId();
                String group = data.getString(path + ".group");
                if (group == null) { tell(player, "<yellow>У вас нет активного ранга KeyRanks.</yellow>"); return true; }
                changeGroup(player.getUniqueId(), group, false);
                data.set(path, null); saveStores();
                tell(player, "<green>Ваш ранг снят.</green>");
                log("RANK_OFF", player.getName());
                return true;
            }
            case "remove" -> {
                if (!require(sender, "key.admin")) return true;
                if (args.length < 2) { tell(sender, "<red>/key remove <ник></red>"); return true; }
                UUID id = uuid(args[1]);
                String path = "players." + id;
                changeGroup(id, data.getString(path + ".group"), false);
                data.set(path, null);
                ConfigurationSection issued = data.getConfigurationSection("issued");
                if (issued != null) for (String key : new HashSet<>(issued.getKeys(false))) {
                    if (id.toString().equals(data.getString("issued." + key + ".owner"))) data.set("issued." + key, null);
                }
                saveStores(); tell(sender, "<green>Ключи и ранг игрока сняты.</green>");
                log("KEY_REMOVE", sender.getName() + " -> " + args[1]);
                return true;
            }
            case "list" -> {
                if (!require(sender, "key.admin")) return true;
                tell(sender, "<gold>Активные ключи:</gold>");
                ConfigurationSection issued = data.getConfigurationSection("issued");
                if (issued != null) for (String key : issued.getKeys(false)) {
                    String path = "issued." + key;
                    if (data.getInt(path + ".uses") < data.getInt(path + ".max-uses", 1))
                        tell(sender, "<yellow>" + key + " — " + data.getString(path + ".owner") + " — " + data.getString(path + ".rank") + "</yellow>");
                }
                return true;
            }
            case "history" -> {
                if (!require(sender, "key.curator")) return true;
                if (args.length < 2) { tell(sender, "<red>/key history <ник></red>"); return true; }
                UUID id = uuid(args[1]); tell(sender, "<gold>История " + args[1] + ":</gold>");
                ConfigurationSection issued = data.getConfigurationSection("issued");
                if (issued != null) for (String key : issued.getKeys(false)) {
                    String path = "issued." + key;
                    if (id.toString().equals(data.getString(path + ".owner")))
                        tell(sender, "<yellow>" + key + " | " + data.getString(path + ".rank") + " | uses=" + data.getInt(path + ".uses") + "</yellow>");
                }
                String activeRank = data.getString("players." + id + ".rank");
                if (activeRank != null) tell(sender, "<green>Активный ранг: " + activeRank + "</green>");
                return true;
            }
            case "reload" -> {
                if (!require(sender, "key.admin")) return true;
                reloadConfig(); tell(sender, "<green>Конфигурация перезагружена.</green>");
                log("RELOAD", sender.getName()); return true;
            }
            case "blacklist" -> { return blacklistCommand(sender, args); }
            default -> { return true; }
        }
    }

    private boolean redeem(CommandSender sender, String keyInput) {
        if (!require(sender, "key.use")) return true;
        if (!(sender instanceof Player player)) { tell(sender, "<red>Команда доступна только игроку.</red>"); return true; }
        UUID uuid = player.getUniqueId();
        if (isBlacklisted(uuid)) { tell(player, getConfig().getString("messages.blacklisted", "<red>Вы в чёрном списке.</red>")); return true; }
        if (luckPerms == null) { tell(player, "<red>Система рангов временно недоступна: LuckPerms не найден.</red>"); return true; }

        Deque<Long> queue = attempts.computeIfAbsent(uuid, ignored -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        long window = getConfig().getLong("antibruteforce.window-seconds", 60L) * 1000L;
        synchronized (queue) {
            while (!queue.isEmpty() && now - queue.peekFirst() > window) queue.removeFirst();
            if (queue.size() >= getConfig().getInt("antibruteforce.max-attempts", 5)) {
                tell(player, "<red>Слишком много попыток. Попробуйте позже.</red>"); return true;
            }
            queue.addLast(now);
        }

        String keyPath = "issued." + keyInput.toLowerCase(Locale.ROOT);
        if (!data.contains(keyPath + ".rank") || data.getInt(keyPath + ".uses") >= data.getInt(keyPath + ".max-uses", 1)
                || !uuid.toString().equals(data.getString(keyPath + ".owner"))
                || !isActive(data.getLong(keyPath + ".until", -1L))) {
            tell(player, getConfig().getString("messages.invalid-key", "<red>Ключ недействителен.</red>")); return true;
        }
        String playerPath = "players." + uuid;
        if (data.contains(playerPath + ".group")) { tell(player, "<yellow>У вас уже есть активный ранг KeyRanks.</yellow>"); return true; }

        String rank = data.getString(keyPath + ".rank");
        String group = data.getString(keyPath + ".group");
        long until = data.getLong(keyPath + ".until", -1L);
        data.set(keyPath + ".uses", data.getInt(keyPath + ".uses") + 1);
        data.set(playerPath + ".rank", rank);
        data.set(playerPath + ".group", group);
        data.set(playerPath + ".until", until);
        data.set(playerPath + ".activated", now);
        saveStores();
        changeGroup(uuid, group, true);
        tell(player, getConfig().getString("messages.success", "<green>Вы получили ранг {rank}!</green>").replace("{rank}", displayFor(rank)));
        player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
        Bukkit.broadcast(mini.deserialize("<gold>✦</gold> <white>" + player.getName() + " получил ранг " + displayFor(rank) + "</white>"));
        log("KEY_REDEEM", player.getName() + " key=" + keyInput + " rank=" + rank);
        return true;
    }

    private boolean blacklistCommand(CommandSender sender, String[] args) {
        if (args.length < 2) { tell(sender, "<red>/key blacklist add/remove/list/check</red>"); return true; }
        String action = args[1].toLowerCase(Locale.ROOT);
        if (action.equals("list") || action.equals("check")) {
            if (!require(sender, "key.curator")) return true;
            if (action.equals("list")) {
                tell(sender, "<gold>Чёрный список:</gold>");
                for (String id : blacklist.getKeys(false))
                    tell(sender, "<yellow>" + playerName(UUID.fromString(id)) + " — " + blacklist.getString(id + ".reason", "Без причины") + "</yellow>");
            } else if (args.length >= 3) {
                UUID id = uuid(args[2]);
                tell(sender, isBlacklisted(id) ? "<red>Игрок в ЧС.</red>" : "<green>Игрока нет в ЧС.</green>");
            } else tell(sender, "<red>/key blacklist check <ник></red>");
            return true;
        }
        if (!require(sender, "key.admin")) return true;
        if (args.length < 3) { tell(sender, "<red>Укажите ник игрока.</red>"); return true; }
        UUID id = uuid(args[2]);
        if (action.equals("add")) {
            String duration = "-1";
            String reason = "Без причины";
            if (args.length >= 4) {
                if (args[args.length - 1].matches("-1|[0-9]+[dhm]")) {
                    duration = args[args.length - 1];
                    if (args.length > 4) reason = String.join(" ", Arrays.copyOfRange(args, 3, args.length - 1));
                } else reason = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
            }
            String path = id.toString();
            blacklist.set(path + ".until", toExpiry(duration, "-1"));
            blacklist.set(path + ".reason", reason);
            String playerPath = "players." + id;
            changeGroup(id, data.getString(playerPath + ".group"), false);
            data.set(playerPath, null);
            ConfigurationSection issued = data.getConfigurationSection("issued");
            if (issued != null) for (String key : new HashSet<>(issued.getKeys(false))) {
                if (id.toString().equals(data.getString("issued." + key + ".owner"))) data.set("issued." + key, null);
            }
            saveStores();
            Player online = Bukkit.getPlayer(id);
            if (online != null) tell(online, "<red>Вы добавлены в ЧС. Причина: " + reason + "; срок: " + duration + "</red>");
            tell(sender, "<green>Игрок добавлен в ЧС.</green>");
            log("BLACKLIST_ADD", sender.getName() + " -> " + playerName(id) + " reason=" + reason + " duration=" + duration);
            return true;
        }
        if (action.equals("remove")) {
            blacklist.set(id.toString(), null); saveStores();
            Player online = Bukkit.getPlayer(id);
            if (online != null) tell(online, "<green>Вы удалены из чёрного списка.</green>");
            tell(sender, "<green>Игрок удалён из ЧС.</green>");
            log("BLACKLIST_REMOVE", sender.getName() + " -> " + playerName(id));
            return true;
        }
        tell(sender, "<red>Неизвестная команда ЧС.</red>");
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return List.of("help", "add", "redeem", "off", "remove", "list", "history", "reload", "blacklist");
        if (args.length == 2 && args[0].equalsIgnoreCase("blacklist")) return List.of("add", "remove", "list", "check");
        return Collections.emptyList();
    }
}
