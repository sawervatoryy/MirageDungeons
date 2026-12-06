package org.github.sawervatoryy.mirageDungeons;

import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * Уникальные механики уровней (секция mechanics в config.yml):
 * ARROW_RAIN — обстрел сверху (спасает крыша), PULSE — волна с отбрасыванием и эффектами,
 * REINFORCEMENTS — подкрепления, LIGHTNING — молнии с уроном, SENTRIES — стражи печати
 * (пока живы, ядро нельзя разрушить), AMBIENT — частицы вокруг ядра.
 * Работает раз в секунду из DungeonManager.tick() и только если рядом есть игроки.
 */
public final class Mechanics {

    /** Игроки дальше этого расстояния от ядра механики не видят и не запускаются. */
    private static final double VIEW = 48;

    private final MirageDungeons plugin;
    private final DungeonManager mgr;
    private final Map<String, Integer> counters = new HashMap<>();
    private final Map<String, Set<UUID>> reinforcements = new HashMap<>();
    private final Random rnd = new Random();

    Mechanics(MirageDungeons plugin, DungeonManager mgr) {
        this.plugin = plugin;
        this.mgr = mgr;
    }

    /** Забыть состояние данжа (при удалении). */
    void forget(Dungeon d) {
        String prefix = d.id + "#";
        counters.keySet().removeIf(k -> k.startsWith(prefix));
        reinforcements.keySet().removeIf(k -> k.startsWith(prefix));
    }

    // ------------------------------------------------------------------ появление данжа

    /** Стражи печати появляются вместе с данжем и запечатывают ядро. */
    void onSpawn(Dungeon d, LevelConfig lvl, World w) {
        int total = 0;
        for (LevelConfig.Mechanic mc : lvl.mechanics) {
            if (mc.type != LevelConfig.MechType.SENTRIES || mc.mob == null) {
                continue;
            }
            int r = mc.mob.radius > 0 ? mc.mob.radius : lvl.guardianRadius;
            for (int i = 0; i < mc.amount; i++) {
                LivingEntity le = mgr.spawnMob(d, w, mgr.mobLocation(d, w, r, lvl.shieldLayers.size()), mc.mob, 0, false);
                if (le == null) {
                    continue;
                }
                le.getPersistentDataContainer().set(plugin.items().sentry, PersistentDataType.BYTE, (byte) 1);
                AttributeInstance follow = le.getAttribute(Attribute.FOLLOW_RANGE);
                if (follow != null) {
                    follow.setBaseValue(Math.max(8, mc.radius));   // стражи не уходят далеко от ядра
                }
                total++;
            }
        }
        d.sentries = total;
    }

    /** Страж печати погиб. Когда не остаётся ни одного, печать с ядра снимается. */
    void sentryDied(Dungeon d, LivingEntity le) {
        if (d.sentries <= 0) {
            return;
        }
        d.sentries--;
        World w = le.getWorld();
        for (Player p : playersNear(w, le.getLocation(), 40)) {
            if (d.sentries > 0) {
                plugin.msg().send(p, "seal-guard-down", "count", d.sentries);
            } else {
                plugin.msg().send(p, "seal-broken");
            }
        }
        if (d.sentries == 0) {
            w.playSound(mgr.guardLocation(d), "block.beacon.deactivate", 2f, 1f);
            mgr.fire("seal-broken", d, le.getKiller(), le.getLocation());
        }
        mgr.save();
    }

    // ------------------------------------------------------------------ тик

    void tick(Dungeon d, LevelConfig lvl, World w) {
        if (lvl.mechanics.isEmpty() || !w.isChunkLoaded(d.guardX >> 4, d.guardZ >> 4)) {
            return;
        }
        Location gl = mgr.guardLocation(d);
        List<Player> viewers = playersNear(w, gl, VIEW);
        if (viewers.isEmpty()) {
            return;
        }
        for (int i = 0; i < lvl.mechanics.size(); i++) {
            LevelConfig.Mechanic mc = lvl.mechanics.get(i);
            if (mc.type == LevelConfig.MechType.SENTRIES) {
                if (d.state == Dungeon.State.ACTIVE) {
                    syncSentries(d, w);
                }
                continue;
            }
            if (!mc.phases.contains(d.state)) {
                continue;
            }
            String key = d.id + "#" + i;
            if (counters.merge(key, 1, Integer::sum) < mc.interval) {
                continue;
            }
            counters.put(key, 0);
            if (mc.chance < 100 && rnd.nextDouble() * 100 >= mc.chance) {
                continue;
            }
            switch (mc.type) {
                case ARROW_RAIN -> arrowRain(w, gl, mc);
                case PULSE -> pulse(w, gl, mc);
                case REINFORCEMENTS -> reinforce(d, lvl, w, key, gl, mc);
                case LIGHTNING -> lightning(w, gl, mc);
                case AMBIENT -> ambient(w, gl, mc);
                default -> { }
            }
        }
    }

    /** Раз в 10 секунд сверяем счётчик стражей с реально живыми (на случай, если страж пропал без смерти). */
    private void syncSentries(Dungeon d, World w) {
        if (d.sentries <= 0) {
            return;
        }
        String key = d.id + "#sync";
        if (counters.merge(key, 1, Integer::sum) < 10) {
            return;
        }
        counters.put(key, 0);
        int gcx = d.guardX >> 4;
        int gcz = d.guardZ >> 4;
        int found = 0;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (!w.isChunkLoaded(gcx + dx, gcz + dz)) {
                    return;     // часть территории не загружена — не гадаем
                }
                for (Entity e : w.getChunkAt(gcx + dx, gcz + dz).getEntities()) {
                    var pdc = e.getPersistentDataContainer();
                    if (!e.isDead() && pdc.has(plugin.items().sentry, PersistentDataType.BYTE)
                            && d.id.equals(pdc.get(plugin.items().dungeon, PersistentDataType.STRING))) {
                        found++;
                    }
                }
            }
        }
        boolean old = System.currentTimeMillis() - d.createdAt > 30_000L;
        if ((found == 0 && old) || (found > 0 && found < d.sentries)) {
            d.sentries = found;
            mgr.save();
        }
    }

    // ------------------------------------------------------------------ механики

    /** Стрелы падают на игроков сверху. Игрок под крышей (любой блок над головой) в безопасности. */
    private void arrowRain(World w, Location gl, LevelConfig.Mechanic mc) {
        for (Player p : playersNear(w, gl, mc.radius)) {
            if (covered(p, mc.height)) {
                continue;
            }
            for (int a = 0; a < mc.amount; a++) {
                Location at = p.getLocation().add((rnd.nextDouble() * 2 - 1) * mc.spread, mc.height,
                        (rnd.nextDouble() * 2 - 1) * mc.spread);
                if (at.getY() >= w.getMaxHeight() - 1) {
                    continue;
                }
                Arrow ar = w.spawn(at, Arrow.class);
                ar.setVelocity(new Vector(0, -1.6, 0));
                ar.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
                if (mc.damage > 0) {
                    ar.setDamage(mc.damage);
                }
            }
            sound(w, p.getLocation(), mc.sound);
        }
    }

    /** Волна от ядра: кольцо частиц, отбрасывание, урон и эффекты. */
    private void pulse(World w, Location gl, LevelConfig.Mechanic mc) {
        Particle part = mc.particle != null ? mc.particle : Particle.END_ROD;
        for (int a = 0; a < 360; a += 10) {
            double rad = Math.toRadians(a);
            w.spawnParticle(part, gl.getX() + Math.cos(rad) * mc.radius, gl.getY() + 0.5,
                    gl.getZ() + Math.sin(rad) * mc.radius, 1, 0, 0, 0, 0);
        }
        sound(w, gl, mc.sound);
        for (Player p : playersNear(w, gl, mc.radius)) {
            for (PotionEffect pe : mc.effects) {
                p.addPotionEffect(pe);
            }
            if (mc.push > 0) {
                Vector v = p.getLocation().toVector().subtract(gl.toVector());
                v.setY(0);
                if (v.lengthSquared() < 0.01) {
                    v = new Vector(rnd.nextDouble() - 0.5, 0, rnd.nextDouble() - 0.5);
                }
                v.normalize().multiply(mc.push).setY(0.4);
                p.setVelocity(v);
            }
            if (mc.damage > 0) {
                p.damage(mc.damage);
            }
        }
    }

    /** Подкрепления: каждые interval секунд появляются новые мобы, но не больше max-alive одновременно. */
    private void reinforce(Dungeon d, LevelConfig lvl, World w, String key, Location gl, LevelConfig.Mechanic mc) {
        if (mc.mob == null || playersNear(w, gl, mc.radius).isEmpty()) {
            return;
        }
        Set<UUID> alive = reinforcements.computeIfAbsent(key, k -> new HashSet<>());
        alive.removeIf(id -> {
            Entity e = Bukkit.getEntity(id);
            return e == null || e.isDead();
        });
        int room = mc.maxAlive - alive.size();
        int r = mc.mob.radius > 0 ? mc.mob.radius : lvl.guardianRadius + 2;
        for (int i = 0; i < Math.min(mc.amount, room); i++) {
            Location loc = mgr.mobLocation(d, w, r, lvl.shieldLayers.size());
            LivingEntity le = mgr.spawnMob(d, w, loc, mc.mob, 0, false);
            if (le == null) {
                continue;
            }
            alive.add(le.getUniqueId());
            if (mc.particle != null) {
                w.spawnParticle(mc.particle, loc.clone().add(0, 1, 0), 25, 0.4, 0.8, 0.4, 0.05);
            }
            sound(w, loc, mc.sound);
        }
    }

    /** Молния рядом со случайным игроком: урон получают те, кто стоит рядом с ударом под открытым небом. */
    private void lightning(World w, Location gl, LevelConfig.Mechanic mc) {
        List<Player> targets = playersNear(w, gl, mc.radius);
        if (targets.isEmpty()) {
            return;
        }
        Player t = targets.get(rnd.nextInt(targets.size()));
        Location at = t.getLocation().add((rnd.nextDouble() * 2 - 1) * mc.spread, 0,
                (rnd.nextDouble() * 2 - 1) * mc.spread);
        w.strikeLightningEffect(at);
        if (mc.damage > 0) {
            for (Player p : targets) {
                double dx = p.getLocation().getX() - at.getX();
                double dz = p.getLocation().getZ() - at.getZ();
                if (dx * dx + dz * dz <= 6.25 && !covered(p, 40)) {
                    p.damage(mc.damage);
                }
            }
        }
        sound(w, at, mc.sound);
    }

    /** Частицы вокруг ядра — сразу видно, с каким уровнем имеешь дело. */
    private void ambient(World w, Location gl, LevelConfig.Mechanic mc) {
        Particle part = mc.particle != null ? mc.particle : Particle.END_ROD;
        w.spawnParticle(part, gl.clone().add(0, 0.5, 0), mc.particleCount, mc.spread, mc.spread * 0.6, mc.spread, 0.02);
    }

    // ------------------------------------------------------------------ вспомогательное

    private List<Player> playersNear(World w, Location at, double radius) {
        List<Player> out = new ArrayList<>();
        double r2 = radius * radius;
        for (Player p : w.getPlayers()) {
            if (p.getGameMode() != GameMode.SPECTATOR && p.getLocation().distanceSquared(at) <= r2) {
                out.add(p);
            }
        }
        return out;
    }

    /** Над головой игрока в пределах distance блоков есть блок (крыша). */
    private boolean covered(Player p, double distance) {
        RayTraceResult rt = p.getWorld().rayTraceBlocks(p.getEyeLocation(), new Vector(0, 1, 0), distance,
                FluidCollisionMode.NEVER, true);
        return rt != null;
    }

    /** Формат: имя:громкость:высота, например block.beacon.activate:2:1 */
    private void sound(World w, Location at, String s) {
        if (s == null || s.isBlank()) {
            return;
        }
        String[] p = s.split(":");
        float vol = 1f;
        float pitch = 1f;
        try {
            if (p.length > 1) {
                vol = Float.parseFloat(p[1].trim());
            }
            if (p.length > 2) {
                pitch = Float.parseFloat(p[2].trim());
            }
        } catch (NumberFormatException ignored) {
            // значения по умолчанию
        }
        w.playSound(at, p[0].trim(), vol, pitch);
    }
}
