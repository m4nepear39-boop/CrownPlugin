package com.crescent.crown;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class CrownPlugin extends JavaPlugin implements Listener {

    private NamespacedKey crownKey;
    private NamespacedKey kbKey; // knockback resistance bonus, only with a full netherite set

    private final Map<UUID, Integer> kills = new HashMap<>();
    private final Set<UUID> active = new HashSet<>();
    private final Map<UUID, String> origTeam = new HashMap<>(); // team a player was in before wearing the crown

    private File dataFile;
    private Scoreboard sb;
    private Component prefix;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        crownKey = new NamespacedKey(this, "is_crown");
        kbKey = new NamespacedKey(this, "crown_set_knockback");
        loadKills();
        setupTeams();

        getServer().getPluginManager().registerEvents(this, this);
        // keeps glow, nametag and knockback bonus in sync with who is wearing the crown
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 5L);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (active.contains(p.getUniqueId())) removeEffects(p);
        }
        removeCrownTeams();
        saveKills();
    }

    // ---------------------------------------------------------------- crown item (a golden helmet)

    public ItemStack createCrown() {
        ItemStack item = new ItemStack(Material.GOLDEN_HELMET);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Crown", TextColor.color(0xFFD700))
                .decoration(TextDecoration.ITALIC, false).decorate(TextDecoration.BOLD));
        meta.lore(List.of(
                Component.text("Wear it to glow forever.", NamedTextColor.YELLOW)
                        .decoration(TextDecoration.ITALIC, false),
                Component.text("If you die, your killer steals ALL your kills.", NamedTextColor.RED)
                        .decoration(TextDecoration.ITALIC, false)));
        meta.setUnbreakable(true);

        // Netherite helmet strength: 3 armor, 3 toughness + Protection IV
        meta.addAttributeModifier(Attribute.ARMOR, new AttributeModifier(
                new NamespacedKey(this, "crown_armor"), 3.0,
                AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.HEAD));
        meta.addAttributeModifier(Attribute.ARMOR_TOUGHNESS, new AttributeModifier(
                new NamespacedKey(this, "crown_toughness"), 3.0,
                AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.HEAD));
        meta.addEnchant(Enchantment.PROTECTION, 4, true);
        meta.addItemFlags(ItemFlag.HIDE_ENCHANTS, ItemFlag.HIDE_UNBREAKABLE);
        meta.setEnchantmentGlintOverride(false);
        meta.setMaxStackSize(1);

        meta.getPersistentDataContainer().set(crownKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isCrown(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(crownKey, PersistentDataType.BYTE);
    }

    private boolean wearing(Player p) {
        return isCrown(p.getInventory().getHelmet());
    }

    // ---------------------------------------------------------------- teams / nametag

    private void setupTeams() {
        sb = Bukkit.getScoreboardManager().getMainScoreboard();
        removeCrownTeams(); // leftovers from an old run
        Team old = sb.getTeam("crescent_crown");
        if (old != null) old.unregister();

        if (getConfig().getBoolean("use-pack-icon", true)) {
            prefix = Component.text("\uE000", NamedTextColor.WHITE)
                    .font(Key.key("crescent", "crown_icon"))
                    .append(Component.text(" ", NamedTextColor.WHITE).font(Key.key("minecraft", "default")));
        } else {
            prefix = Component.text("\u265B ", NamedTextColor.GOLD);
        }
    }

    private void removeCrownTeams() {
        if (sb == null) return;
        for (Team t : new ArrayList<>(sb.getTeams())) {
            if (t.getName().startsWith("cc_")) {
                try { t.unregister(); } catch (IllegalStateException ignored) {}
            }
        }
    }

    // One crown team per color, so the glow takes the color of the player's own team.
    private Team crownTeam(NamedTextColor color) {
        String name = "cc_" + (color == null ? "none" : NamedTextColor.NAMES.key(color));
        Team t = sb.getTeam(name);
        if (t == null) {
            t = sb.registerNewTeam(name);
            if (color != null) t.color(color);
            t.prefix(prefix);
        }
        return t;
    }

    // ---------------------------------------------------------------- main loop

    private void tick() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (wearing(p)) {
                applyEffects(p);
            } else if (active.contains(p.getUniqueId())) {
                removeEffects(p);
            }
        }
    }

    private void applyEffects(Player p) {
        active.add(p.getUniqueId());

        // infinite glow
        PotionEffect cur = p.getPotionEffect(PotionEffectType.GLOWING);
        if (cur == null || !cur.isInfinite()) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.GLOWING,
                    PotionEffect.INFINITE_DURATION, 0, false, false, false));
        }

        // knockback resistance only while wearing netherite chestplate + leggings + boots too
        updateKnockback(p, fullNetherite(p));

        // nametag + tab list crown, glow color = the player's own team color
        Team curTeam = sb.getEntryTeam(p.getName());
        if (curTeam == null || !curTeam.getName().startsWith("cc_")) {
            NamedTextColor teamColor = null;
            if (curTeam != null) {
                origTeam.put(p.getUniqueId(), curTeam.getName());
                if (curTeam.hasColor()) {
                    try {
                        TextColor tc = curTeam.color();
                        if (tc instanceof NamedTextColor n) teamColor = n;
                    } catch (IllegalStateException ignored) {}
                }
                curTeam.removeEntry(p.getName());
            }
            crownTeam(teamColor).addEntry(p.getName());
            p.playerListName(prefix.append(Component.text(p.getName())));
        }
    }

    private void removeEffects(Player p) {
        active.remove(p.getUniqueId());
        updateKnockback(p, false);

        PotionEffect cur = p.getPotionEffect(PotionEffectType.GLOWING);
        if (cur != null && cur.isInfinite()) p.removePotionEffect(PotionEffectType.GLOWING);

        Team inCrown = sb.getEntryTeam(p.getName());
        if (inCrown != null && inCrown.getName().startsWith("cc_")) inCrown.removeEntry(p.getName());
        String back = origTeam.remove(p.getUniqueId());
        if (back != null) {
            Team orig = sb.getTeam(back);
            if (orig != null) orig.addEntry(p.getName());
        }
        p.playerListName(null);
    }

    private boolean fullNetherite(Player p) {
        var inv = p.getInventory();
        return inv.getChestplate() != null && inv.getChestplate().getType() == Material.NETHERITE_CHESTPLATE
                && inv.getLeggings() != null && inv.getLeggings().getType() == Material.NETHERITE_LEGGINGS
                && inv.getBoots() != null && inv.getBoots().getType() == Material.NETHERITE_BOOTS;
    }

    private AttributeModifier findKb(AttributeInstance a) {
        for (AttributeModifier m : a.getModifiers()) {
            if (kbKey.equals(m.getKey())) return m;
        }
        return null;
    }

    private void updateKnockback(Player p, boolean enabled) {
        AttributeInstance a = p.getAttribute(Attribute.KNOCKBACK_RESISTANCE);
        if (a == null) return;
        AttributeModifier cur = findKb(a);
        if (enabled && cur == null) {
            a.addModifier(new AttributeModifier(kbKey, 0.1,
                    AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.ANY));
        } else if (!enabled && cur != null) {
            a.removeModifier(cur);
        }
    }

    // ---------------------------------------------------------------- events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        updateKnockback(e.getPlayer(), false); // clean up if the server stopped while it was worn
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (active.contains(e.getPlayer().getUniqueId())) removeEffects(e.getPlayer());
    }

    @EventHandler
    public void onItemSpawn(ItemSpawnEvent e) {
        if (isCrown(e.getEntity().getItemStack())) {
            e.getEntity().setInvulnerable(true); // fire / lava / explosions can't destroy it
            e.getEntity().setGlowing(true);
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        Player killer = victim.getKiller();
        if (killer == null || killer.equals(victim)) return;

        int gained = 1;
        boolean stolen = false;
        if (wearing(victim)) { // helmet is still equipped inside the death event
            gained += getKills(victim.getUniqueId());
            setKills(victim.getUniqueId(), 0);
            stolen = true;
        }
        int total = getKills(killer.getUniqueId()) + gained;
        setKills(killer.getUniqueId(), total);

        if (stolen && getConfig().getBoolean("messages", true)) {
            killer.sendMessage(Component.text("You killed the crown holder and stole all their kills! You now have "
                    + total + " kills.", NamedTextColor.GOLD));
            victim.sendMessage(Component.text(killer.getName()
                    + " stole all your kills. You now have 0.", NamedTextColor.RED));
        }
    }

    // ---------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (cmd.getName().equalsIgnoreCase("kills")) {
            UUID id;
            String name;
            if (args.length == 0) {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Usage: /kills <player>");
                    return true;
                }
                id = p.getUniqueId();
                name = null;
            } else {
                OfflinePlayer t = Bukkit.getOfflinePlayer(args[0]);
                if (!t.hasPlayedBefore() && !t.isOnline()) {
                    sender.sendMessage(Component.text("Player not found.", NamedTextColor.RED));
                    return true;
                }
                id = t.getUniqueId();
                name = t.getName();
            }
            int k = getKills(id);
            sender.sendMessage(Component.text(
                    name == null ? "You have " + k + " kills." : name + " has " + k + " kills.",
                    NamedTextColor.YELLOW));
            return true;
        }

        if (cmd.getName().equalsIgnoreCase("crown")) {
            if (args.length >= 1 && args[0].equalsIgnoreCase("give")) {
                Player target = args.length >= 2 ? Bukkit.getPlayerExact(args[1])
                        : (sender instanceof Player p ? p : null);
                if (target == null) {
                    sender.sendMessage(Component.text("Usage: /crown give [player]", NamedTextColor.RED));
                    return true;
                }
                target.getInventory().addItem(createCrown()).values()
                        .forEach(left -> target.getWorld().dropItemNaturally(target.getLocation(), left));
                sender.sendMessage(Component.text("Gave the crown to " + target.getName() + ".", NamedTextColor.GOLD));
                return true;
            }
            sender.sendMessage(Component.text("Usage: /crown give [player]", NamedTextColor.RED));
            return true;
        }
        return false;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String a, String[] args) {
        if (c.getName().equalsIgnoreCase("crown") && args.length == 1) return List.of("give");
        return null; // default: online player names
    }

    // ---------------------------------------------------------------- kill storage

    private int getKills(UUID id) {
        return kills.getOrDefault(id, 0);
    }

    private void setKills(UUID id, int v) {
        kills.put(id, v);
        saveKills();
    }

    private void loadKills() {
        dataFile = new File(getDataFolder(), "kills.yml");
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        if (y.getConfigurationSection("kills") == null) return;
        for (String k : y.getConfigurationSection("kills").getKeys(false)) {
            try { kills.put(UUID.fromString(k), y.getInt("kills." + k)); } catch (IllegalArgumentException ignored) {}
        }
    }

    private void saveKills() {
        YamlConfiguration y = new YamlConfiguration();
        kills.forEach((k, v) -> y.set("kills." + k, v));
        try {
            getDataFolder().mkdirs();
            y.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save kills.yml: " + ex.getMessage());
        }
    }
}
