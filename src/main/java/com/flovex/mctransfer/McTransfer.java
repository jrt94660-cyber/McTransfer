package com.flovex.mctransfer;

import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.event.block.Action;
import com.destroystokyo.paper.event.server.PaperServerListPingEvent;
import org.bukkit.block.Block;
import org.bukkit.Location;
import org.bukkit.FluidCollisionMode;
import org.bukkit.plugin.java.JavaPlugin;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.event.ClickCallback;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class McTransfer extends JavaPlugin implements TabExecutor, Listener {
    private NamespacedKey paperKey;
    private NamespacedKey serverKey;
    private final Map<String, ServerStatus> statuses = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        paperKey = new NamespacedKey(this, "server_selector_compass");
        serverKey = new NamespacedKey(this, "menu_server_key");
        getServer().getPluginManager().registerEvents(this, this);
        migrateLegacyDestination();
        var command = getCommand("transfer");
        if (command == null) {
            getLogger().severe("The transfer command is missing from plugin.yml; disabling McTransfer.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        command.setExecutor(this);
        command.setTabCompleter(this);

        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new McTransferExpansion(this).register();
            getLogger().info("PlaceholderAPI expansion registered.");
        } else {
            getLogger().info("PlaceholderAPI not found; server display placeholders are disabled.");
        }
        startStatusPolling();
        getLogger().info("McTransfer enabled. Native transfers do not require a proxy.");
    }

    @Override
    public void onDisable() {
        if (getServer().getScheduler() != null) {
            getServer().getScheduler().cancelTasks(this);
        }
    }

    private void migrateLegacyDestination() {
        if (getConfig().isConfigurationSection("servers.economy")) return;
        var legacy = getConfig().getConfigurationSection("servers.flovexsmp");
        if (legacy == null) legacy = getConfig().getConfigurationSection("servers.smpflovex");
        if (legacy == null) return;
        Map<String, Object> values = legacy.getValues(true);
        getConfig().createSection("servers.economy", values);
        getConfig().set("servers.flovexsmp", null);
        getConfig().set("servers.smpflovex", null);
        saveConfig();
        getLogger().info("Migrated legacy destination to server key 'economy'.");
    }
    private void startStatusPolling() {
        getServer().getScheduler().runTaskTimerAsynchronously(this, () -> {
            var section = getConfig().getConfigurationSection("servers");
            if (section == null) return;
            int configured = 0;
            for (String key : section.getKeys(false)) {
                if (++configured > 5) {
                    getLogger().warning("Only the first 5 configured servers are polled for status; remove extra entries.");
                    break;
                }
                String path = "servers." + key + ".java.";
                String host = getConfig().getString(path + "host", "");
                int port = getConfig().getInt(path + "port", -1);
                if (host == null || host.isBlank() || port < 1 || port > 65535) {
                    statuses.put(key.toLowerCase(Locale.ROOT), ServerStatus.offline());
                    continue;
                }
                statuses.put(key.toLowerCase(Locale.ROOT), ping(host, port));
            }
        }, 20L, Math.max(20L, getConfig().getLong("status.refresh-seconds", 30L) * 20L));
    }

    private ServerStatus ping(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1800);
            socket.setSoTimeout(1800);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            DataInputStream in = new DataInputStream(socket.getInputStream());

            ByteArrayOutputStream handshakeBytes = new ByteArrayOutputStream();
            DataOutputStream handshake = new DataOutputStream(handshakeBytes);
            writeVarInt(handshake, 0);
            writeVarInt(handshake, -1);
            writeString(handshake, host);
            handshake.writeShort(port);
            writeVarInt(handshake, 1);
            writePacket(out, handshakeBytes.toByteArray());

            ByteArrayOutputStream requestBytes = new ByteArrayOutputStream();
            DataOutputStream request = new DataOutputStream(requestBytes);
            writeVarInt(request, 0);
            writePacket(out, requestBytes.toByteArray());

            readVarInt(in); // packet length
            int packetId = readVarInt(in);
            if (packetId != 0) return ServerStatus.offline();
            int jsonLength = readVarInt(in);
            if (jsonLength < 1 || jsonLength > 1_000_000) return ServerStatus.offline();
            byte[] jsonBytes = new byte[jsonLength];
            in.readFully(jsonBytes);
            String json = new String(jsonBytes, StandardCharsets.UTF_8);
            int online = jsonInt(json, "online");
            int max = jsonInt(json, "max");
            if (online < 0 || max < 0) return ServerStatus.offline();
            return new ServerStatus(true, online, max);
        } catch (Exception ignored) {
            return ServerStatus.offline();
        }
    }

    private int jsonInt(String json, String key) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    private void writePacket(DataOutputStream out, byte[] payload) throws IOException {
        writeVarInt(out, payload.length);
        out.write(payload);
        out.flush();
    }

    private void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.write(bytes);
    }

    private void writeVarInt(DataOutputStream out, int value) throws IOException {
        while ((value & -128) != 0) {
            out.writeByte(value & 127 | 128);
            value >>>= 7;
        }
        out.writeByte(value);
    }

    private int readVarInt(DataInputStream in) throws IOException {
        int value = 0;
        int position = 0;
        byte current;
        do {
            current = in.readByte();
            value |= (current & 127) << position++ * 7;
            if (position > 5) throw new IOException("VarInt is too big");
        } while ((current & 128) == 128);
        return value;
    }

    ServerStatus getStatus(String server) {
        return statuses.getOrDefault(server.toLowerCase(Locale.ROOT), ServerStatus.offline());
    }

    String getServerDisplayName(String server) {
        return getConfig().getString("servers." + server + ".display-name", server);
    }

    String getMotdLine(String line) {
        return getConfig().getString("motd." + line, "");
    }

    String getMotdIcon() {
        return getConfig().getString("motd.icon", "random");
    }

    record ServerStatus(boolean online, int players, int maxPlayers) {
        static ServerStatus offline() { return new ServerStatus(false, 0, 0); }
    }


    @EventHandler
    public void onServerListPing(PaperServerListPingEvent event) {
        if (!getConfig().getBoolean("server-list.enabled", true)) return;
        String line1 = getConfig().getString("server-list.motd.line1", "&b&lMANILA MC");
        String line2 = getConfig().getString("server-list.motd.line2", "&fJoin Discord for updates");
        String line3 = getConfig().getString("server-list.motd.line3", "");
        String combined = applyStatusPlaceholders(line1 + "\n" + line2 + (line3.isBlank() ? "" : "\n" + line3));
        combined = combined.replace("<online_players>", String.valueOf(getTotalOnlinePlayers()))
                .replace("<max_players>", String.valueOf(getTotalMaxPlayers()));
        event.setMotd(renderMotd(combined));
        event.setMaxPlayers(getConfig().getInt("server-list.max-players", 1000));
        if (getConfig().getBoolean("server-list.use-aggregate-player-count", true)) {
            event.setNumPlayers(getTotalOnlinePlayers());
        }
    }

    private String applyStatusPlaceholders(String text) {
        var section = getConfig().getConfigurationSection("servers");
        if (section == null) return text;
        for (String key : section.getKeys(false)) {
            ServerStatus status = getStatus(key);
            String token = "<server_" + key.toLowerCase(Locale.ROOT) + "_";
            text = text.replace(token + "online>", status.online() ? String.valueOf(status.players()) : "0")
                    .replace(token + "max>", status.online() ? String.valueOf(status.maxPlayers()) : "0")
                    .replace(token + "status>", status.online() ? "Online" : "Offline")
                    .replace(token + "name>", ChatColor.stripColor(ChatColor.translateAlternateColorCodes('&',
                            getConfig().getString("servers." + key + ".display-name", key))));
        }
        return text;
    }

    private int getTotalOnlinePlayers() {
        int total = 0;
        var section = getConfig().getConfigurationSection("servers");
        if (section != null) for (String key : section.getKeys(false)) {
            if (getConfig().getBoolean("servers." + key + ".enabled", true)) {
                ServerStatus status = getStatus(key);
                if (status.online()) total += status.players();
            }
        }
        return total;
    }

    private int getTotalMaxPlayers() {
        int total = 0;
        var section = getConfig().getConfigurationSection("servers");
        if (section != null) for (String key : section.getKeys(false)) {
            if (getConfig().getBoolean("servers." + key + ".enabled", true)) {
                ServerStatus status = getStatus(key);
                if (status.online()) total += status.maxPlayers();
            }
        }
        return total;
    }

    private String renderMotd(String input) {
        Matcher gradient = Pattern.compile("(?is)<gradient:(#[0-9a-f]{6}):(#[0-9a-f]{6})>(.*?)</gradient>").matcher(input);
        StringBuffer result = new StringBuffer();
        while (gradient.find()) {
            String replacement = applyGradient(gradient.group(3), gradient.group(1), gradient.group(2));
            gradient.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        gradient.appendTail(result);
        String text = result.toString()
                .replaceAll("(?i)<shadow:[^>]*>", "")
                .replaceAll("(?i)</shadow>", "")
                .replaceAll("(?i)</color>", "")
                .replaceAll("(?i)<(?:b|bold)>", "§l")
                .replaceAll("(?i)</(?:b|bold)>", "§r");
        Matcher colors = Pattern.compile("(?i)<color:(#[0-9a-f]{6})>").matcher(text);
        result = new StringBuffer();
        while (colors.find()) colors.appendReplacement(result, Matcher.quoteReplacement(hexColor(colors.group(1))));
        colors.appendTail(result);
        return ChatColor.translateAlternateColorCodes('&', result.toString());
    }

    private String applyGradient(String text, String start, String end) {
        int[] a = hexRgb(start), b = hexRgb(end);
        int count = text.codePointCount(0, text.length());
        if (count == 0) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0, offset = 0; i < count; i++) {
            int cp = text.codePointAt(offset);
            offset += Character.charCount(cp);
            double t = count == 1 ? 0 : (double) i / (count - 1);
            int r = (int) Math.round(a[0] + (b[0] - a[0]) * t);
            int g = (int) Math.round(a[1] + (b[1] - a[1]) * t);
            int bl = (int) Math.round(a[2] + (b[2] - a[2]) * t);
            out.append(hexColor(String.format("#%02X%02X%02X", r, g, bl))).appendCodePoint(cp);
        }
        return out.toString();
    }

    private int[] hexRgb(String hex) {
        return new int[] { Integer.parseInt(hex.substring(1, 3), 16),
                Integer.parseInt(hex.substring(3, 5), 16), Integer.parseInt(hex.substring(5, 7), 16) };
    }

    private String hexColor(String hex) {
        String value = hex.substring(1);
        return "§x§" + value.charAt(0) + "§" + value.charAt(1) + "§" + value.charAt(2)
                + "§" + value.charAt(3) + "§" + value.charAt(4) + "§" + value.charAt(5);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        // Remove any existing selector papers first, so rejoining never creates duplicates.
        for (int slot = 0; slot < player.getInventory().getSize(); slot++) {
            ItemStack existing = player.getInventory().getItem(slot);
            if (isSelectorPaper(existing)) {
                player.getInventory().setItem(slot, null);
            }
        }
        player.getInventory().setItem(4, createSelectorPaper());
    }

    private ItemStack createSelectorPaper() {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.translateAlternateColorCodes('&', getConfig().getString("menu.paper-name", "&b&lServer Selector")));
        meta.setLore(colorLore(getConfig().getStringList("menu.paper-lore")));
        meta.addEnchant(Enchantment.UNBREAKING, 1, true);
        meta.getPersistentDataContainer().set(paperKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private List<String> colorLore(List<String> lines) {
        List<String> result = new ArrayList<>();
        for (String line : lines) result.add(ChatColor.translateAlternateColorCodes('&', line));
        return result;
    }

    private boolean isSelectorPaper(ItemStack item) {
        if (item == null || item.getType() != Material.PAPER || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(paperKey, PersistentDataType.BYTE);
    }

    @EventHandler
    public void onCompassInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (!isSelectorPaper(event.getItem())) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        // Dialog packets are not understood by older Java clients. Unknown protocol
        // versions are treated conservatively and receive the inventory GUI.
        if (supportsNativeDialogs(player)) openJavaServerDialog(player);
        else openServerMenu(player);
    }

    @EventHandler
    public void onCompassDrop(PlayerDropItemEvent event) {
        if (isSelectorPaper(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler
    public void onCompassInventoryClick(InventoryClickEvent event) {
        if (isSelectorPaper(event.getCurrentItem()) || isSelectorPaper(event.getCursor())) event.setCancelled(true);
        if (!isServerMenu(event.getView())) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || !clicked.hasItemMeta()) return;
        String target = clicked.getItemMeta().getPersistentDataContainer().get(serverKey, PersistentDataType.STRING);
        if (target == null || !getConfig().isConfigurationSection("servers." + target) || !getConfig().getBoolean("servers." + target + ".enabled", true)) return;
        event.getWhoClicked().closeInventory();
        if (event.getWhoClicked() instanceof Player player) {
            String path = "servers." + target;
            boolean bedrock = isBedrockPlayer(player);
            String edition = path + (bedrock ? ".bedrock" : ".java");
            String host = getConfig().getString(edition + ".host", "").trim();
            int port = getConfig().getInt(edition + ".port", -1);
            String name = getConfig().getString(path + ".display-name", target);
            if (host.isBlank() || port < 1 || port > 65535) {
                send(player, "transfer-failed");
                return;
            }
            transfer(player, name, host, port);
        }
    }

    @EventHandler
    public void onMenuDrag(InventoryDragEvent event) {
        if (isServerMenu(event.getView())) event.setCancelled(true);
    }

    private boolean supportsNativeDialogs(Player player) {
        if (isBedrockPlayer(player)) return false;
        int minimumProtocol = Math.max(0, getConfig().getInt("menu.dialog-min-protocol", 772));
        try {
            // Paper exposes the connecting client's protocol through NetworkClient.
            Method getProtocolVersion = player.getClass().getMethod("getProtocolVersion");
            Object result = getProtocolVersion.invoke(player);
            if (!(result instanceof Number number)) return false;
            int protocolVersion = number.intValue();
            return protocolVersion >= minimumProtocol;
        } catch (ReflectiveOperationException | LinkageError exception) {
            getLogger().fine("Could not determine protocol version for " + player.getName()
                    + "; using the chest GUI.");
            return false;
        }
    }

    private void openJavaServerDialog(Player player) {
        var section = getConfig().getConfigurationSection("servers");
        if (section == null || section.getKeys(false).isEmpty()) {
            player.sendMessage(ChatColor.RED + "No transfer destinations are configured.");
            return;
        }

        List<ActionButton> buttons = new ArrayList<>();
        for (String key : section.getKeys(false)) {
            String base = "servers." + key;
            if (!getConfig().getBoolean(base + ".enabled", true)) continue;

            String displayName = getConfig().getString(base + ".display-name", key);
            ServerStatus status = getStatus(key);
            String statusLine = status.online()
                    ? "Online: " + status.players() + "/" + status.maxPlayers()
                    : "Offline";
            Component label = LegacyComponentSerializer.legacyAmpersand().deserialize(displayName);
            Component tooltip = Component.text(statusLine + " • Click to connect");

            buttons.add(ActionButton.builder(label)
                    .tooltip(tooltip)
                    .width(200)
                    .action(DialogAction.customClick((view, audience) -> {
                        if (!(audience instanceof Player targetPlayer)) return;
                        String destinationPath = "servers." + key;
                        String host = getConfig().getString(destinationPath + ".java.host", "").trim();
                        int port = getConfig().getInt(destinationPath + ".java.port", -1);
                        String name = getConfig().getString(destinationPath + ".display-name", key);
                        if (host.isBlank() || port < 1 || port > 65535) {
                            send(targetPlayer, "transfer-failed");
                            return;
                        }
                        transfer(targetPlayer, name, host, port);
                    }, ClickCallback.Options.builder().uses(1).build()))
                    .build());
        }

        if (buttons.isEmpty()) {
            player.sendMessage(ChatColor.RED + "No enabled transfer destinations are configured.");
            return;
        }

        Component title = LegacyComponentSerializer.legacyAmpersand()
                .deserialize(getConfig().getString("menu.dialog-title", "&8Select a Server"));
        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(title)
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(
                                Component.text("Choose a server to connect to."))))
                        .build())
                .type(DialogType.multiAction(buttons, null, 1)));
        player.showDialog(dialog);
    }

    private void openServerMenu(Player player) {
        var section = getConfig().getConfigurationSection("servers");
        if (section == null || section.getKeys(false).isEmpty()) {
            player.sendMessage(ChatColor.RED + "No transfer destinations are configured.");
            return;
        }
        Inventory menu = getServer().createInventory(null, 27,
                ChatColor.translateAlternateColorCodes('&', getConfig().getString("menu.title", "&8Server Selector")));
        int[] slots = {10, 12, 14, 16, 22};
        int count = 0;
        for (String key : section.getKeys(false)) {
            if (!getConfig().getBoolean("servers." + key + ".enabled", true)) continue;
            if (count >= slots.length) break;
            String base = "servers." + key;
            String materialName = getConfig().getString(base + ".menu-item", "NETHER_STAR");
            Material material = Material.matchMaterial(materialName);
            if (material == null || material.isAir()) material = Material.NETHER_STAR;
            ItemStack icon = new ItemStack(material);
            ItemMeta meta = icon.getItemMeta();
            String display = getConfig().getString(base + ".display-name", key);
            meta.setDisplayName(ChatColor.translateAlternateColorCodes('&', display));
            List<String> lore = new ArrayList<>();
            lore.add(ChatColor.GRAY + "Online: " + (getStatus(key).online() ? getStatus(key).players() : 0));
            lore.add(ChatColor.GRAY + "Click to connect");
            meta.setLore(lore);
            meta.getPersistentDataContainer().set(serverKey, PersistentDataType.STRING, key);
            icon.setItemMeta(meta);
            menu.setItem(slots[count++], icon);
        }
        player.openInventory(menu);
    }

    private boolean isServerMenu(InventoryView view) {
        return view != null && view.getTopInventory().getSize() == 27
                && view.getTitle().equals(ChatColor.translateAlternateColorCodes('&',
                    getConfig().getString("menu.title", "&8Server Selector")));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("mctransfer.admin")) {
                send(sender, "no-permission");
                return true;
            }
            reloadConfig();
            migrateLegacyDestination();
            send(sender, "reloaded");
            return true;
        }
        if (!(sender instanceof Player player)) {
            send(sender, "player-only");
            return true;
        }
        if (!player.hasPermission("mctransfer.use")) {
            send(player, "no-permission");
            return true;
        }
        if (args.length != 1) {
            send(player, "usage");
            return true;
        }

        String requested = args[0].toLowerCase(Locale.ROOT);
        String base = "servers." + requested;
        if (getConfig().isConfigurationSection(base) && !getConfig().getBoolean(base + ".enabled", true)) {
            send(player, "unknown-server", "%server%", args[0]);
            return true;
        }
        if (!getConfig().isConfigurationSection(base)) {
            if (getConfig().getBoolean("allow-direct-java-addresses", false) && !isBedrockPlayer(player)) {
                return transfer(player, args[0], args[0], 25565);
            }
            send(player, "unknown-server", "%server%", args[0]);
            return true;
        }

        boolean bedrock = isBedrockPlayer(player);
        String editionPath = base + (bedrock ? ".bedrock" : ".java");
        String host = getConfig().getString(editionPath + ".host", "").trim();
        int port = getConfig().getInt(editionPath + ".port", -1);
        String displayName = getConfig().getString(base + ".display-name", requested);
        if (host.isEmpty() || port < 1 || port > 65535) {
            getLogger().warning("Invalid " + (bedrock ? "Bedrock" : "Java") + " destination: " + requested);
            send(player, "transfer-failed");
            return true;
        }
        getLogger().info("Transfer request: " + player.getName() + " -> " + displayName + " (" + host + ":" + port + ")");
        return transfer(player, displayName, host, port);
    }

    private boolean transfer(Player player, String displayName, String host, int port) {
        send(player, "transferring", "%server%", displayName);
        try {
            player.transfer(host, port);
        } catch (IllegalStateException | IllegalArgumentException exception) {
            getLogger().warning("Transfer failed for " + player.getName() + ": " + exception.getMessage());
            send(player, "transfer-failed");
        } catch (RuntimeException exception) {
            getLogger().warning("Unexpected transfer error for " + player.getName() + ": " + exception.getMessage());
            send(player, "transfer-failed");
        }
        return true;
    }

    private boolean isBedrockPlayer(Player player) {
        if (getServer().getPluginManager().getPlugin("Geyser-Spigot") == null
                && getServer().getPluginManager().getPlugin("Geyser") == null) return false;
        try {
            Class<?> apiClass = Class.forName("org.geysermc.geyser.api.GeyserApi");
            Object api = apiClass.getMethod("api").invoke(null);
            if (api == null) return false;
            Method check = apiClass.getMethod("isBedrockPlayer", java.util.UUID.class);
            return Boolean.TRUE.equals(check.invoke(api, player.getUniqueId()));
        } catch (ReflectiveOperationException | LinkageError exception) {
            getLogger().warning("Could not query Geyser API; treating " + player.getName() + " as Java.");
            return false;
        }
    }

    private void send(CommandSender sender, String key, String... replacements) {
        String message = getConfig().getString("messages." + key, "&cMissing message: " + key);
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            message = message.replace(replacements[i], replacements[i + 1]);
        }
        sender.sendMessage(ChatColor.translateAlternateColorCodes('&',
                getConfig().getString("messages.prefix", "") + message));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) return Collections.emptyList();
        List<String> suggestions = new ArrayList<>();
        String prefix = args[0].toLowerCase(Locale.ROOT);
        if (sender.hasPermission("mctransfer.admin") && "reload".startsWith(prefix)) suggestions.add("reload");
        var section = getConfig().getConfigurationSection("servers");
        if (section != null) for (String server : section.getKeys(false)) {
            if (server.toLowerCase(Locale.ROOT).startsWith(prefix)) suggestions.add(server);
        }
        return suggestions;
    }
}
