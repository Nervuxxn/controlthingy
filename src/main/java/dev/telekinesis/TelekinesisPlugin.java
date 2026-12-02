package dev.telekinesis;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.entity.Entity;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class TelekinesisPlugin extends JavaPlugin implements Listener, TabExecutor {

    private NamespacedKey wandKey;
    private NamespacedKey noGravKey;
    /** One active session per owner, keyed by the owner's UUID. */
    private final Map<UUID, Session> sessions = new HashMap<>();
    /** When each owner's cooldown ends (System.currentTimeMillis). */
    private final Map<UUID, Long> cooldownEnd = new HashMap<>();
    /** True while a shriek is dealing damage, so its own damage event is not treated as a new hit. */
    private boolean blasting;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        wandKey = new NamespacedKey(this, "wand");
        noGravKey = new NamespacedKey(this, "nograv");
        getServer().getPluginManager().registerEvents(this, this);
        // Repair anyone left floating by an earlier version or a crash.
        for (Player p : getServer().getOnlinePlayers()) p.setGravity(true);
        var cmd = getCommand("telekinesis");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
    }

    @Override
    public void onDisable() {
        for (Session s : new ArrayList<>(sessions.values())) {
            end(s, false);
        }
        sessions.clear();
    }

    // ------------------------------------------------------------------ helpers

    private boolean isOwner(Player p) {
        for (String n : getConfig().getStringList("owner-names")) {
            if (n.equalsIgnoreCase(p.getName())) return true;
        }
        return false;
    }

    private boolean isWand(ItemStack item) {
        if (item == null || item.getType() != Material.AMETHYST_SHARD) return false;
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(wandKey, PersistentDataType.BYTE);
    }

    private ItemStack createWand() {
        ItemStack item = new ItemStack(Material.AMETHYST_SHARD);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Telekinesis Amethyst", NamedTextColor.LIGHT_PURPLE)
                .decoration(TextDecoration.ITALIC, false));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(wandKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    // ------------------------------------------------------------------ command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("Usage: /telekinesis <give|reload>");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "give" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Players only.");
                    return true;
                }
                if (!isOwner(p)) return true; // silently ignored for everyone else
                p.getInventory().addItem(createWand());
            }
            case "reload" -> {
                if (!sender.hasPermission("telekinesis.admin")) return true;
                reloadConfig();
                sender.sendMessage("Telekinesis config reloaded.");
            }
            default -> sender.sendMessage("Usage: /telekinesis <give|reload>");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return args.length == 1 ? List.of("give", "reload") : List.of();
    }

    // ------------------------------------------------------------------ events

    /** Hit something with the wand to grab it; hit the held target to fire a sonic shriek at it. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player owner)) return;
        if (!(e.getEntity() instanceof LivingEntity target) || target == owner) return;
        if (!isOwner(owner) || !isWand(owner.getInventory().getItemInMainHand())) return;
        if (!owner.getWorld().equals(target.getWorld())) return;
        if (owner.getLocation().distance(target.getLocation()) > getConfig().getDouble("grab-range", 5.0)) return;

        // Already holding someone: each hit on the held target fires ONE sonic shriek.
        Session held = sessions.get(owner.getUniqueId());
        if (held != null) {
            if (blasting || held.launching || target != held.target) return;
            e.setCancelled(true); // the shriek replaces the normal hit
            int delay = getConfig().getInt("hit-blast-delay-ticks", 8);
            if (held.heldTicks - held.lastBlastTick < delay) return; // anti click-spam
            held.lastBlastTick = held.heldTicks;
            blast(owner, target);
            return;
        }

        long now = System.currentTimeMillis();
        long end = cooldownEnd.getOrDefault(owner.getUniqueId(), 0L);
        if (now < end) {
            long secs = (end - now + 999) / 1000;
            owner.sendActionBar(Component.text("Telekinesis on cooldown: " + secs + "s", NamedTextColor.RED));
            return;
        }

        e.setCancelled(true); // the wand grabs, it does not hurt
        cooldownEnd.put(owner.getUniqueId(),
                now + getConfig().getLong("cooldown-seconds", 10L) * 1000L);
        startGrab(owner, target);
    }

    /** Right click launches the held target. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        switch (e.getAction()) {
            case RIGHT_CLICK_AIR, RIGHT_CLICK_BLOCK -> { }
            default -> { return; }
        }
        Player owner = e.getPlayer();
        Session s = sessions.get(owner.getUniqueId());
        if (s == null || s.launching) return;
        if (!isOwner(owner) || !isWand(owner.getInventory().getItemInMainHand())) return;
        e.setCancelled(true);
        startLaunch(s);
    }

    /** Sneak releases the target without launching. */
    @EventHandler
    public void onSneak(PlayerToggleSneakEvent e) {
        if (!e.isSneaking()) return;
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s != null && !s.launching) end(s, true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        for (Session s : new ArrayList<>(sessions.values())) {
            if (s.owner.getUniqueId().equals(id) || s.target.getUniqueId().equals(id)) {
                end(s, false);
            }
        }
    }

    /** Players are never left floating: always restore gravity on join and respawn. */
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        e.getPlayer().setGravity(true);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        p.setGravity(true);
        Bukkit.getScheduler().runTask(this, () -> p.setGravity(true));
    }

    /** Mobs saved while held (crash/unload) get their gravity back when they load again. */
    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) {
            if (en.getPersistentDataContainer().has(noGravKey, PersistentDataType.BYTE)) {
                en.setGravity(true);
                en.getPersistentDataContainer().remove(noGravKey);
            }
        }
    }

    // ------------------------------------------------------------------ session logic

    private final class Session {
        final Player owner;
        final LivingEntity target;
        final boolean hadGravity;
        boolean launching;
        int launchRemaining;
        int heldTicks;
        int lastBlastTick = -1000;
        BukkitTask task;

        Session(Player owner, LivingEntity target) {
            this.owner = owner;
            this.target = target;
            this.hadGravity = target.hasGravity();
        }
    }

    private void startGrab(Player owner, LivingEntity target) {
        Session s = new Session(owner, target);
        sessions.put(owner.getUniqueId(), s);
        if (!(target instanceof Player)) { // players are held with slow falling + teleport only
            target.setGravity(false);
            target.getPersistentDataContainer().set(noGravKey, PersistentDataType.BYTE, (byte) 1);
        }
        owner.getWorld().playSound(target.getLocation(), Sound.ENTITY_ALLAY_ITEM_GIVEN,
                SoundCategory.PLAYERS, 0.7f, 0.8f);
        s.task = Bukkit.getScheduler().runTaskTimer(this, () -> tick(s), 0L, 1L);
    }

    private void tick(Session s) {
        if (!s.owner.isOnline() || s.owner.isDead() || !s.target.isValid() || s.target.isDead()
                || !s.owner.getWorld().equals(s.target.getWorld())) {
            end(s, false);
            return;
        }
        freeze(s.target);

        if (!s.launching) {
            double breakDist = getConfig().getDouble("break-distance", 12.0);
            if (s.owner.getLocation().distance(s.target.getLocation()) > breakDist) {
                end(s, true); // target got stuck behind blocks, let go
                return;
            }
            hold(s);
            s.target.getWorld().spawnParticle(Particle.WITCH, s.target.getLocation().add(0, 1, 0),
                    5, 0.3, 0.4, 0.3, 0.01);

            int holdTicks = getConfig().getInt("hold-time-seconds", 10) * 20;
            s.heldTicks++;
            if (s.heldTicks >= holdTicks) {
                startLaunch(s); // time is up: automatic launch
                return;
            }
            if (s.heldTicks % 20 == 0) {
                int left = (holdTicks - s.heldTicks) / 20;
                s.owner.sendActionBar(Component.text("Auto launch in " + left + "s", NamedTextColor.LIGHT_PURPLE));
            }
        } else {
            launchStep(s);
        }
    }

    /** Keep the target locked in place client-side, blind, and safe from falling. */
    private void freeze(LivingEntity t) {
        t.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 20, 10, false, false, false));
        t.addPotionEffect(new PotionEffect(PotionEffectType.JUMP_BOOST, 20, 128, false, false, false));
        t.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 60, 0, false, false, false));
        t.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 40, 0, false, false, false));
        t.setVelocity(new Vector(0, 0, 0));
        t.setFallDistance(0f);
    }

    private void hold(Session s) {
        double hold = getConfig().getDouble("hold-distance", 3.0);
        double yOff = getConfig().getDouble("hold-y-offset", 1.2);
        Location eye = s.owner.getEyeLocation();
        Vector dir = eye.getDirection();

        double dist = hold;
        RayTraceResult hit = s.owner.getWorld().rayTraceBlocks(eye, dir, hold, FluidCollisionMode.NEVER, true);
        if (hit != null) {
            dist = Math.max(0.5, eye.toVector().distance(hit.getHitPosition()) - 0.6);
        }
        Location dest = eye.clone().add(dir.clone().multiply(dist)).subtract(0, yOff, 0);
        moveSafely(s.target, dest); // never into or through blocks
    }

    /**
     * Moves the entity towards dest in small steps and stops before the first position
     * where its hitbox would overlap a block. Stops targets being dragged underground
     * or through walls. Returns true if dest was reached.
     */
    private boolean moveSafely(LivingEntity t, Location dest) {
        Location cur = t.getLocation();
        World w = cur.getWorld();
        Vector delta = dest.toVector().subtract(cur.toVector());
        double len = delta.length();
        if (len < 1.0E-4) return true;

        int steps = (int) Math.min(200, Math.ceil(len / 0.25));
        BoundingBox box = t.getBoundingBox();
        Location last = null;
        boolean reached = true;
        for (int i = 1; i <= steps; i++) {
            Vector off = delta.clone().multiply((double) i / steps);
            BoundingBox moved = box.clone().shift(off).expand(-0.01);
            if (w.hasCollisionsIn(moved)) {
                reached = false;
                break;
            }
            last = cur.clone().add(off);
        }
        if (last != null) {
            last.setYaw(cur.getYaw());
            last.setPitch(cur.getPitch());
            t.teleport(last);
        }
        return reached;
    }

    private void startLaunch(Session s) {
        s.launching = true;
        s.launchRemaining = getConfig().getInt("launch-ticks", 12);

        s.owner.getWorld().spawnParticle(Particle.EXPLOSION, s.target.getLocation().add(0, 1, 0),
                3, 0.3, 0.3, 0.3, 0);
    }

    private void launchStep(Session s) {
        Vector dir = s.owner.getEyeLocation().getDirection();
        Location next = s.target.getLocation().add(dir.multiply(getConfig().getDouble("launch-step", 1.5)));
        boolean reached = moveSafely(s.target, next);
        s.target.getWorld().spawnParticle(Particle.CLOUD, s.target.getLocation().add(0, 1, 0),
                6, 0.2, 0.2, 0.2, 0.02);
        if (!reached || --s.launchRemaining <= 0) end(s, true); // hit a wall or time is up
    }

    private void blast(Player owner, LivingEntity target) {
        if (!target.isValid() || target.isDead()) return;
        Location at = target.getLocation().add(0, 1, 0);
        target.getWorld().spawnParticle(Particle.SONIC_BOOM, at, 1);
        target.getWorld().playSound(at, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 1.5f, 1f);

        int witherTicks = getConfig().getInt("wither-seconds", 5) * 20;
        target.addPotionEffect(new PotionEffect(PotionEffectType.WITHER, witherTicks, 0));

        double dmg = getConfig().getDouble("blast-damage", 10.0);
        target.setNoDamageTicks(0); // make sure every blast lands
        blasting = true;
        try {
            DamageSource src = DamageSource.builder(DamageType.SONIC_BOOM)
                    .withCausingEntity(owner)
                    .withDirectEntity(owner)
                    .build();
            target.damage(dmg, src);
        } catch (Throwable t) {
            target.damage(dmg, owner); // fallback if the damage source API is unavailable
        } finally {
            blasting = false;
        }
    }

    /** Ends a session. slowFall = give a few seconds of slow falling so the target lands safely. */
    private void end(Session s, boolean slowFall) {
        if (s.task != null) s.task.cancel();
        sessions.remove(s.owner.getUniqueId(), s);

        LivingEntity t = s.target;
        // Always restore gravity, even if the target died while held.
        if (t instanceof Player) {
            t.setGravity(true);
        } else {
            t.setGravity(s.hadGravity);
            t.getPersistentDataContainer().remove(noGravKey);
        }
        if (t.isValid()) {
            t.removePotionEffect(PotionEffectType.SLOWNESS);
            t.removePotionEffect(PotionEffectType.JUMP_BOOST);
            t.removePotionEffect(PotionEffectType.BLINDNESS);
            t.removePotionEffect(PotionEffectType.SLOW_FALLING);
            if (slowFall) {
                t.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 120, 0, false, false, false));
            }
        }
    }
}
