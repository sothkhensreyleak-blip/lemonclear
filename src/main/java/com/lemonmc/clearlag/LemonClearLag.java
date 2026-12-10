package com.lemonmc.clearlag;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class LemonClearLag extends JavaPlugin implements Listener {

    private final Set<Material> protectedMaterials = EnumSet.noneOf(Material.class);
    private final Map<String, Integer> redstoneChunkCounts = new ConcurrentHashMap<>();
    private final Set<String> suppressedRedstoneChunks = ConcurrentHashMap.newKeySet();
    private final Set<UUID> recentItemChunks = ConcurrentHashMap.newKeySet();

    private BukkitTask cycleTask;
    private BukkitTask msptTask;
    private BukkitTask itemTask;
    private BukkitTask redstoneResetTask;

    private int secondsRemaining = 180;
    private long lastTickNano = System.nanoTime();
    private double smoothedMspt = 5.0;
    private long lastEmergencyClearMs = 0L;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        Bukkit.getPluginManager().registerEvents(this, this);
        startTasks();

        getLogger().info("LemonClearLag enabled for 1.21.11.");
    }

    @Override
    public void onDisable() {
        stopTasks();
        redstoneChunkCounts.clear();
        suppressedRedstoneChunks.clear();
        recentItemChunks.clear();
        getLogger().info("LemonClearLag disabled.");
    }

    private void loadSettings() {
        protectedMaterials.clear();
        List<String> protectedList = getConfig().getStringList("item-drop-cleaner.protected-materials");
        for (String name : protectedList) {
            if (name == null) {
                continue;
            }
            Material mat = Material.matchMaterial(name.trim().toUpperCase(Locale.ROOT));
            if (mat != null) {
                protectedMaterials.add(mat);
            }
        }
        secondsRemaining = Math.max(10, getConfig().getInt("auto-clear.interval-seconds", 180));
    }

    private void startTasks() {
        stopTasks();

        int intervalSec = Math.max(10, getConfig().getInt("auto-clear.interval-seconds", 180));
        secondsRemaining = intervalSec;
        if (getConfig().getBoolean("auto-clear.enabled", true)) {
            cycleTask = Bukkit.getScheduler().runTaskTimer(this, () -> tickThreeMinuteCycle(intervalSec), 20L, 20L);
        }

        int msptInterval = Math.max(5, getConfig().getInt("mspt-monitor.check-interval-ticks", 20));
        if (getConfig().getBoolean("mspt-monitor.enabled", true)) {
            msptTask = Bukkit.getScheduler().runTaskTimer(this, this::monitorAndSmoothMspt, msptInterval, msptInterval);
        }

        int itemInterval = Math.max(10, getConfig().getInt("item-drop-cleaner.check-interval-ticks", 40));
        if (getConfig().getBoolean("item-drop-cleaner.enabled", true)) {
            itemTask = Bukkit.getScheduler().runTaskTimer(this, this::cleanExcessItems, itemInterval, itemInterval);
        }

        int redstoneWindow = Math.max(10, getConfig().getInt("redstone-limiter.window-ticks", 20));
        redstoneResetTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            redstoneChunkCounts.clear();
            suppressedRedstoneChunks.clear();
        }, redstoneWindow, redstoneWindow);
    }

    private void stopTasks() {
        if (cycleTask != null) {
            cycleTask.cancel();
            cycleTask = null;
        }
        if (msptTask != null) {
            msptTask.cancel();
            msptTask = null;
        }
        if (itemTask != null) {
            itemTask.cancel();
            itemTask = null;
        }
        if (redstoneResetTask != null) {
            redstoneResetTask.cancel();
            redstoneResetTask = null;
        }
    }

    private void tickThreeMinuteCycle(int intervalSec) {
        int warnBefore = Math.max(0, getConfig().getInt("auto-clear.warning-seconds-before", 10));
        if (warnBefore > 0 && secondsRemaining > 0 && secondsRemaining <= warnBefore) {
            String warnMsg = getConfig().getString(
                    "messages.countdown-warning",
                    "&eᴄʟᴇᴀʀ ʟᴀɢ ɪɴ &c{seconds}ꜱ &7ꜰᴏʀ ꜱᴍᴏᴏᴛʜ ᴘɪɴɢ & ᴍꜱᴘᴛ..."
            ).replace("{seconds}", String.valueOf(secondsRemaining));
            broadcastFormatted(warnMsg);
        }

        secondsRemaining--;
        if (secondsRemaining <= 0) {
            secondsRemaining = intervalSec;
            performThreeMinuteSmoothClear();
        }
    }

    private void performThreeMinuteSmoothClear() {
        boolean clearItems = getConfig().getBoolean("auto-clear.clear-items", true);
        boolean clearEntities = getConfig().getBoolean("auto-clear.clear-lag-entities", true);
        boolean smoothPingChunks = getConfig().getBoolean("auto-clear.smooth-ping-and-chunks", true);

        ClearResult result = clearLagSources(clearItems, clearEntities);
        if (smoothPingChunks) {
            smoothChunksAndNettyQueues();
        }

        double mspt = getCurrentMspt();
        double tps = getCurrentTps();
        double avgPing = getAveragePlayerPing();

        String msg = getConfig().getString(
                "messages.auto-cleared",
                "&aᴄʟᴇᴀʀ ʟᴀɢ ᴄᴏᴍᴘʟᴇᴛᴇ &8(&3ᴍɪɴ ᴄʏᴄʟᴇ&8) &8» &7ᴄʟᴇᴀʀᴇᴅ &e{items} &7ɪᴛᴇᴍꜱ & &d{entities} &7ᴇɴᴛɪᴛɪᴇꜱ &8| &bᴘɪɴɢ: &f{avg_ping}ᴍꜱ &8| &eᴍꜱᴘᴛ: &f{mspt}ᴍꜱ &8| &aᴛᴘꜱ: &f{tps}"
        ).replace("{items}", String.valueOf(result.itemsRemoved))
         .replace("{entities}", String.valueOf(result.entitiesRemoved))
         .replace("{avg_ping}", String.format(Locale.US, "%.1f", avgPing))
         .replace("{mspt}", String.format(Locale.US, "%.1f", mspt))
         .replace("{tps}", String.format(Locale.US, "%.1f", tps));

        broadcastFormatted(msg);
    }

    private void smoothChunksAndNettyQueues() {
        redstoneChunkCounts.clear();
        suppressedRedstoneChunks.clear();
        recentItemChunks.clear();
        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                if (chunk.getEntities().length == 0) {
                    chunk.setForceLoaded(false);
                }
            }
        }
    }

    private double getAveragePlayerPing() {
        int count = 0;
        long totalPing = 0L;
        for (Player player : Bukkit.getOnlinePlayers()) {
            try {
                totalPing += Math.max(0, player.getPing());
                count++;
            } catch (Throwable ignored) {
            }
        }
        if (count == 0) {
            return 0.0;
        }
        return (double) totalPing / count;
    }

    private double getCurrentMspt() {
        long now = System.nanoTime();
        long elapsedNanos = Math.max(1L, now - lastTickNano);
        lastTickNano = now;

        int interval = Math.max(1, getConfig().getInt("mspt-monitor.check-interval-ticks", 20));
        double measuredMspt = (elapsedNanos / 1_000_000.0) / interval;

        try {
            double avgTickTime = Bukkit.getAverageTickTime();
            if (avgTickTime > 0.0) {
                measuredMspt = avgTickTime;
            }
        } catch (Throwable ignored) {
        }

        smoothedMspt = (smoothedMspt * 0.65) + (measuredMspt * 0.35);
        return smoothedMspt;
    }

    private double getCurrentTps() {
        try {
            double[] tps = Bukkit.getTPS();
            if (tps != null && tps.length > 0) {
                return Math.min(20.0, tps[0]);
            }
        } catch (Throwable ignored) {
        }
        return Math.min(20.0, 1000.0 / Math.max(50.0, smoothedMspt));
    }

    private void monitorAndSmoothMspt() {
        double currentMspt = getCurrentMspt();
        double threshold = getConfig().getDouble("mspt-monitor.emergency-mspt-threshold", 45.0);
        long cooldownMs = Math.max(1L, getConfig().getLong("mspt-monitor.emergency-cooldown-seconds", 15L)) * 1000L;

        if (currentMspt >= threshold) {
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastEmergencyClearMs >= cooldownMs) {
                lastEmergencyClearMs = nowMs;
                performEmergencyClear(currentMspt);
            }
        }
    }

    private void performEmergencyClear(double mspt) {
        boolean clearItems = getConfig().getBoolean("mspt-monitor.clear-items-on-spike", true);
        boolean clearEntities = getConfig().getBoolean("mspt-monitor.clear-lag-entities-on-spike", true);
        boolean suppressRedstone = getConfig().getBoolean("mspt-monitor.suppress-redstone-on-spike", true);

        ClearResult result = clearLagSources(clearItems, clearEntities);

        if (suppressRedstone) {
            for (World world : Bukkit.getWorlds()) {
                for (Chunk chunk : world.getLoadedChunks()) {
                    suppressedRedstoneChunks.add(chunkKey(chunk));
                }
            }
            redstoneChunkCounts.clear();
        }

        double tps = getCurrentTps();
        double avgPing = getAveragePlayerPing();
        String msg = getConfig().getString(
                "messages.emergency-cleared",
                "&c&lᴍꜱᴘᴛ ꜱᴘɪᴋᴇ ᴅᴇᴛᴇᴄᴛᴇᴅ &8(&f{mspt}ᴍꜱ&8) &7- ᴄʟᴇᴀʀᴇᴅ &e{items} ɪᴛᴇᴍꜱ &7& &d{entities} ᴇɴᴛɪᴛɪᴇꜱ &8| &bᴘɪɴɢ: &f{avg_ping}ᴍꜱ &8| &aᴛᴘꜱ: &f{tps}"
        ).replace("{mspt}", String.format(Locale.US, "%.1f", mspt))
         .replace("{items}", String.valueOf(result.itemsRemoved))
         .replace("{entities}", String.valueOf(result.entitiesRemoved))
         .replace("{avg_ping}", String.format(Locale.US, "%.1f", avgPing))
         .replace("{tps}", String.format(Locale.US, "%.1f", tps));

        broadcastFormatted(msg);
    }

    private void cleanExcessItems() {
        int maxPerChunk = Math.max(1, getConfig().getInt("item-drop-cleaner.max-items-per-chunk", 64));
        int maxTotalWorld = Math.max(10, getConfig().getInt("item-drop-cleaner.max-total-world-items", 800));

        Map<String, Integer> chunkItemCounts = new HashMap<>();
        int totalItems = 0;

        for (World world : Bukkit.getWorlds()) {
            for (Item item : world.getEntitiesByClass(Item.class)) {
                if (!item.isValid() || item.isDead()) {
                    continue;
                }
                if (isProtectedItem(item.getItemStack())) {
                    continue;
                }
                totalItems++;
                String key = chunkKey(item.getLocation().getChunk());
                chunkItemCounts.merge(key, 1, Integer::sum);
            }
        }

        int chunkRemoved = 0;
        if (chunkItemCounts.values().stream().anyMatch(c -> c > maxPerChunk)) {
            Map<String, Integer> seenInChunk = new HashMap<>();
            for (World world : Bukkit.getWorlds()) {
                for (Item item : world.getEntitiesByClass(Item.class)) {
                    if (!item.isValid() || item.isDead() || isProtectedItem(item.getItemStack())) {
                        continue;
                    }
                    String key = chunkKey(item.getLocation().getChunk());
                    int count = seenInChunk.merge(key, 1, Integer::sum);
                    if (count > maxPerChunk) {
                        item.remove();
                        chunkRemoved++;
                    }
                }
            }
        }

        int worldRemoved = 0;
        int remainingTotal = Math.max(0, totalItems - chunkRemoved);
        if (remainingTotal > maxTotalWorld) {
            int excess = remainingTotal - maxTotalWorld;
            for (World world : Bukkit.getWorlds()) {
                for (Item item : world.getEntitiesByClass(Item.class)) {
                    if (excess <= 0) {
                        break;
                    }
                    if (!item.isValid() || item.isDead() || isProtectedItem(item.getItemStack())) {
                        continue;
                    }
                    item.remove();
                    worldRemoved++;
                    excess--;
                }
            }
        }

        if (chunkRemoved > 0) {
            String msg = getConfig().getString(
                    "messages.chunk-items-cleaned",
                    "&7ᴄʟᴇᴀʀᴇᴅ &e{count} &7ᴇxᴄᴇꜱꜱ ᴅʀᴏᴘᴘᴇᴅ ɪᴛᴇᴍꜱ ꜰʀᴏᴍ ᴀ ᴄʜᴜɴᴋ ꜰᴏʀ ꜱᴍᴏᴏᴛʜ ᴘɪɴɢ & ᴍꜱᴘᴛ."
            ).replace("{count}", String.valueOf(chunkRemoved));
            broadcastFormatted(msg);
        }

        if (worldRemoved > 0) {
            String msg = getConfig().getString(
                    "messages.world-items-cleaned",
                    "&7ᴄʟᴇᴀʀᴇᴅ &e{count} &7ᴇxᴄᴇꜱꜱ ᴅʀᴏᴘᴘᴇᴅ ɪᴛᴇᴍꜱ ᴛᴏ ᴋᴇᴇᴘ ᴘɪɴɢ & ᴍꜱᴘᴛ ꜱᴍᴏᴏᴛʜ."
            ).replace("{count}", String.valueOf(worldRemoved));
            broadcastFormatted(msg);
        }
    }

    private ClearResult clearLagSources(boolean clearItems, boolean clearEntities) {
        int itemsRemoved = 0;
        int entitiesRemoved = 0;

        for (World world : Bukkit.getWorlds()) {
            if (clearItems) {
                for (Item item : world.getEntitiesByClass(Item.class)) {
                    if (item.isValid() && !item.isDead() && !isProtectedItem(item.getItemStack())) {
                        item.remove();
                        itemsRemoved++;
                    }
                }
            }

            if (clearEntities) {
                for (Entity entity : world.getEntities()) {
                    if (!entity.isValid() || entity.isDead()) {
                        continue;
                    }
                    if (entity instanceof Player || entity instanceof Item) {
                        continue;
                    }
                    if (entity instanceof LivingEntity living && living.getCustomName() != null) {
                        continue;
                    }
                    entity.remove();
                    entitiesRemoved++;
                }
            }
        }

        return new ClearResult(itemsRemoved, entitiesRemoved);
    }

    private boolean isProtectedItem(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return true;
        }
        Material type = stack.getType();
        if (protectedMaterials.contains(type)) {
            return true;
        }
        return Tag.SHULKER_BOXES.isTagged(type);
    }

    private boolean isLimitableRedstoneBlock(Material type) {
        if (type == null || type.isAir() || !type.isBlock()) {
            return false;
        }
        if (Tag.BUTTONS.isTagged(type)
                || Tag.PRESSURE_PLATES.isTagged(type)
                || Tag.TRAPDOORS.isTagged(type)
                || Tag.DOORS.isTagged(type)
                || Tag.FENCE_GATES.isTagged(type)) {
            return true;
        }
        String name = type.name();
        return name.contains("REDSTONE")
                || name.contains("REPEATER")
                || name.contains("COMPARATOR")
                || name.contains("OBSERVER")
                || name.contains("DISPENSER")
                || name.contains("DROPPER")
                || name.contains("PISTON")
                || name.contains("TARGET")
                || name.contains("DAYLIGHT")
                || name.contains("TRIPWIRE")
                || name.contains("NOTE_BLOCK")
                || name.contains("COPPER_BULB")
                || type == Material.LEVER;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        if (!getConfig().getBoolean("item-drop-cleaner.enabled", true)) {
            return;
        }
        Item entity = event.getEntity();
        if (isProtectedItem(entity.getItemStack())) {
            return;
        }

        int maxPerChunk = Math.max(1, getConfig().getInt("item-drop-cleaner.max-items-per-chunk", 64));
        Chunk chunk = entity.getLocation().getChunk();
        int currentInChunk = 0;
        for (Entity e : chunk.getEntities()) {
            if (e instanceof Item item && !isProtectedItem(item.getItemStack())) {
                currentInChunk++;
            }
        }

        if (currentInChunk >= maxPerChunk) {
            event.setCancelled(true);
            String key = chunkKey(chunk);
            UUID chunkId = UUID.nameUUIDFromBytes(key.getBytes());
            if (recentItemChunks.add(chunkId)) {
                Bukkit.getScheduler().runTaskLater(this, () -> recentItemChunks.remove(chunkId), 100L);
                String msg = getConfig().getString(
                        "messages.chunk-items-cleaned",
                        "&7ᴄʟᴇᴀʀᴇᴅ &e{count} &7ᴇxᴄᴇꜱꜱ ᴅʀᴏᴘᴘᴇᴅ ɪᴛᴇᴍꜱ ꜰʀᴏᴍ ᴀ ᴄʜᴜɴᴋ ꜰᴏʀ ꜱᴍᴏᴏᴛʜ ᴘɪɴɢ & ᴍꜱᴘᴛ."
                ).replace("{count}", String.valueOf(currentInChunk));
                broadcastFormatted(msg);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRedstone(BlockRedstoneEvent event) {
        if (!getConfig().getBoolean("redstone-limiter.enabled", true)) {
            return;
        }

        Material blockType = event.getBlock().getType();
        if (!isLimitableRedstoneBlock(blockType)) {
            return;
        }

        Location loc = event.getBlock().getLocation();
        String key = chunkKey(loc.getChunk());

        if (suppressedRedstoneChunks.contains(key)) {
            event.setNewCurrent(0);
            return;
        }

        int maxUpdates = Math.max(10, getConfig().getInt("redstone-limiter.max-updates-per-window", 120));
        int count = redstoneChunkCounts.merge(key, 1, Integer::sum);

        if (count > maxUpdates) {
            event.setNewCurrent(0);
            if (suppressedRedstoneChunks.add(key)) {
                if (getConfig().getBoolean("redstone-limiter.pop-excess-redstone", true)) {
                    String bName = blockType.name();
                    if (bName.contains("REDSTONE_WIRE")
                            || bName.contains("REPEATER")
                            || bName.contains("COMPARATOR")
                            || bName.contains("REDSTONE_TORCH")
                            || bName.contains("OBSERVER")
                            || bName.contains("TARGET")) {
                        event.getBlock().breakNaturally();
                    }
                }
                String msg = getConfig().getString(
                        "messages.redstone-lag-stopped",
                        "&6ʀᴇᴅꜱᴛᴏɴᴇ ꜰᴀʀᴍ/ᴄʟᴏᴄᴋ ꜱᴘɪᴋᴇ ᴅᴇᴛᴇᴄᴛᴇᴅ &8(&e{updates} ᴜᴘᴅᴀᴛᴇꜱ&8) &7- ꜱᴜᴘᴘʀᴇꜱꜱᴇᴅ & ᴄʟᴇᴀʀᴇᴅ ꜰᴏʀ ꜱᴍᴏᴏᴛʜ ᴘɪɴɢ."
                ).replace("{updates}", String.valueOf(count));
                broadcastFormatted(msg);
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("lemonclearlag.admin")) {
            String noPerm = getConfig().getString("messages.no-permission", "&cʏᴏᴜ ᴅᴏ ɴᴏᴛ ʜᴀᴠᴇ ᴘᴇʀᴍɪꜱꜱɪᴏɴ ᴛᴏ ᴜꜱᴇ ᴛʜɪꜱ ᴄᴏᴍᴍᴀɴᴅ.");
            sender.sendMessage(color(getPrefix() + noPerm));
            return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            double mspt = getCurrentMspt();
            double tps = getCurrentTps();
            double avgPing = getAveragePlayerPing();
            sender.sendMessage(color(getPrefix() + "&fɴᴇxᴛ ᴄʟᴇᴀʀ: &3" + secondsRemaining + "ꜱ"
                    + " &8| &bᴘɪɴɢ: &f" + String.format(Locale.US, "%.1fᴍꜱ", avgPing)
                    + " &8| &fᴍꜱᴘᴛ: &e" + String.format(Locale.US, "%.2fᴍꜱ", mspt)
                    + " &8| &fᴛᴘꜱ: &a" + String.format(Locale.US, "%.2f", tps)));
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "clear" -> {
                ClearResult res = clearLagSources(true, true);
                smoothChunksAndNettyQueues();
                double mspt = getCurrentMspt();
                double avgPing = getAveragePlayerPing();
                String msg = getConfig().getString(
                        "messages.manual-clear-done",
                        "&aᴍᴀɴᴜᴀʟ ᴄʟᴇᴀʀ ʟᴀɢ ᴅᴏɴᴇ: &7ʀᴇᴍᴏᴠᴇᴅ &e{items} &7ɪᴛᴇᴍꜱ & &d{entities} &7ᴇɴᴛɪᴛɪᴇꜱ &8| &bᴘɪɴɢ: &f{avg_ping}ᴍꜱ &8| &eᴍꜱᴘᴛ: &f{mspt}ᴍꜱ."
                ).replace("{items}", String.valueOf(res.itemsRemoved))
                 .replace("{entities}", String.valueOf(res.entitiesRemoved))
                 .replace("{avg_ping}", String.format(Locale.US, "%.1f", avgPing))
                 .replace("{mspt}", String.format(Locale.US, "%.1f", mspt));
                sender.sendMessage(color(getPrefix() + msg));
            }
            case "items" -> {
                ClearResult res = clearLagSources(true, false);
                sender.sendMessage(color(getPrefix() + "&7ᴄʟᴇᴀʀᴇᴅ &e" + res.itemsRemoved + " &7ᴅʀᴏᴘᴘᴇᴅ ɪᴛᴇᴍꜱ."));
            }
            case "redstone" -> {
                redstoneChunkCounts.clear();
                suppressedRedstoneChunks.clear();
                sender.sendMessage(color(getPrefix() + "&aʀᴇᴅꜱᴛᴏɴᴇ ꜱᴜᴘᴘʀᴇꜱꜱɪᴏɴ ʀᴇꜱᴇᴛ & ᴄʟᴇᴀʀᴇᴅ."));
            }
            case "reload" -> {
                reloadConfig();
                loadSettings();
                startTasks();
                String msg = getConfig().getString("messages.reloaded", "&aʟᴇᴍᴏɴ ᴄʟᴇᴀʀ ʟᴀɢ ᴄᴏɴꜰɪɢᴜʀᴀᴛɪᴏɴ ʀᴇʟᴏᴀᴅᴇᴅ.");
                sender.sendMessage(color(getPrefix() + msg));
            }
            default -> sender.sendMessage(color(getPrefix() + "&7ᴜꜱᴀɢᴇ: &e/" + label + " [status|clear|items|redstone|reload]"));
        }

        return true;
    }

    private String getPrefix() {
        return getConfig().getString("prefix", "&6&lʟᴇᴍᴏɴ ᴄʟᴇᴀʀ ʟᴀɢ &8» &7");
    }

    private void broadcastFormatted(String message) {
        String formatted = color(getPrefix() + message);
        Bukkit.broadcastMessage(formatted);
    }

    private String color(String raw) {
        return ChatColor.translateAlternateColorCodes('&', SmallCaps.toSmallCaps(raw));
    }

    private String chunkKey(Chunk chunk) {
        return chunk.getWorld().getName() + ":" + chunk.getX() + ":" + chunk.getZ();
    }

    private record ClearResult(int itemsRemoved, int entitiesRemoved) {
    }
}
