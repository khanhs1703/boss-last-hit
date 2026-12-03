package com.example.addon.modules;

import com.example.addon.AddonTemplate;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBossEventPacket;
import net.minecraft.world.BossEvent;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BossLastHit v2 - ho tro NHIEU boss cung luc.
 * Moi boss bar (UUID) co state rieng: maxHP, HP, DMG cua ban, sat thuong 1 hit trung binh.
 * Entity cua boss duoc tim theo ten lay tu boss bar (hoac gan nhat neu chon NEAREST).
 */
public class BossLastHit extends Module {
    private static final Pattern HP = Pattern.compile(
        "(\\d+(?:[.,]\\d+)?)\\s*([KkMmBb]?)\\s*/\\s*(\\d+(?:[.,]\\d+)?)\\s*([KkMmBb]?)");
    private static final Pattern DMG = Pattern.compile(
        "DMG:?\\s*(\\d+(?:[.,]\\d+)?)\\s*([KkMmBb]?)(?:\\s*\\(\\s*[\\d.,]+\\s*%\\s*\\))?");

    public enum MatchMode { NAME, NEAREST }

    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<String> bossBarKeyword = sg.add(new StringSetting.Builder()
        .name("bossbar-keyword")
        .description("Chi theo doi boss bar co tu khoa nay. De trong = moi boss bar.")
        .defaultValue("Boss").build());

    private final Setting<MatchMode> matchMode = sg.add(new EnumSetting.Builder<MatchMode>()
        .name("entity-match")
        .description("NAME: tim mob co ten trung ten boss bar. NEAREST: mob song gan nhat (khong phai nguoi choi).")
        .defaultValue(MatchMode.NAME).build());

    private final Setting<Boolean> autoAttack = sg.add(new BoolSetting.Builder()
        .name("auto-last-hit").defaultValue(false).build());

    private final Setting<Double> range = sg.add(new DoubleSetting.Builder()
        .name("range").defaultValue(4.5).min(1).sliderMax(6).build());

    private final Setting<Double> safety = sg.add(new DoubleSetting.Builder()
        .name("safety-%").defaultValue(10).min(0).max(50).sliderMax(50).build());

    private final Setting<Integer> samples = sg.add(new IntSetting.Builder()
        .name("hit-samples").description("So hit gan nhat dung de tinh trung binh.")
        .defaultValue(6).min(1).sliderMax(20).build());

    private final Setting<Double> manualHit = sg.add(new DoubleSetting.Builder()
        .name("manual-hit-damage").description("0 = tu dong (moi boss rieng).")
        .defaultValue(0).min(0).sliderMax(100000).build());

    private final Setting<Double> fallbackMaxHp = sg.add(new DoubleSetting.Builder()
        .name("fallback-max-hp").defaultValue(10000).min(1).sliderMax(10000000).build());

    private final Setting<Double> minCooldown = sg.add(new DoubleSetting.Builder()
        .name("min-attack-cooldown").defaultValue(0.95).min(0).max(1).build());

    private static class Boss {
        final UUID id;
        Component name;
        float progress = 1f;
        String key = "";
        double max = -1, hp = -1, lastMyDmg = -1, avgHit = 0;
        final Deque<Double> hits = new ArrayDeque<>();
        boolean ready;

        Boss(UUID id) { this.id = id; }
    }

    private final Map<UUID, Boss> bosses = new ConcurrentHashMap<>();
    private int lastMsgTick = -100;

    public BossLastHit() {
        super(AddonTemplate.CATEGORY, "boss-last-hit", "Tinh sat thuong va last hit nhieu loai boss.");
    }

    @Override
    public void onActivate() {
        bosses.values().forEach(b -> { b.hits.clear(); b.lastMyDmg = -1; });
    }

    @Override
    public String getInfoString() {
        Boss b = nearestTracked();
        if (b == null) return null;
        return String.format("%s %.0f/%.0f hit~%.0f%s", b.key, b.hp, b.max, b.avgHit, b.ready ? " LAST!" : "");
    }

    // ---------- Packet ----------
    @EventHandler
    private void onPacket(PacketEvent.Receive event) {
        if (!(event.packet instanceof ClientboundBossEventPacket pkt)) return;

        // Neu loi build: doi "dispatch" thanh "accept".
        pkt.dispatch(new ClientboundBossEventPacket.Handler() {
            @Override
            public void add(UUID id, Component name, float p, BossEvent.BossBarColor c,
                            BossEvent.BossBarOverlay o, boolean darken, boolean music, boolean fog) {
                Boss b = bosses.computeIfAbsent(id, Boss::new);
                b.name = name;
                b.progress = p;
            }

            @Override
            public void remove(UUID id) {
                bosses.remove(id);
            }

            @Override
            public void updateProgress(UUID id, float p) {
                Boss b = bosses.computeIfAbsent(id, Boss::new);
                b.progress = p;
            }

            @Override
            public void updateName(UUID id, Component name) {
                Boss b = bosses.computeIfAbsent(id, Boss::new);
                b.name = name;
            }
        });
    }

    // ---------- Tick ----------
    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.level == null) return;

        String kw = bossBarKeyword.get().trim().toLowerCase();
        Boss target = null;

        for (Boss b : bosses.values()) {
            if (b.name == null) continue;
            String text = b.name.getString();
            if (!kw.isEmpty() && !text.toLowerCase().contains(kw)) continue;
            update(b, text);
            if (b.ready && target == null) target = b;
        }

        if (target == null) return;

        if (mc.player.tickCount - lastMsgTick >= 20) {
            lastMsgTick = mc.player.tickCount;
            info(String.format("LAST HIT! %s: con %.0f HP <= hit %.0f", target.key, target.hp, target.avgHit));
        }

        if (autoAttack.get()) {
            Entity e = findEntity(target);
            if (e != null) attack(e);
        }
    }

    private void update(Boss b, String text) {
        Matcher m = HP.matcher(text);
        b.max = m.find() ? parse(m.group(3), m.group(4)) : fallbackMaxHp.get();
        b.hp = b.progress * b.max;
        b.key = cleanKey(text);

        Matcher d = DMG.matcher(text);
        if (d.find()) {
            double my = parse(d.group(1), d.group(2));
            if (b.lastMyDmg >= 0 && my < b.lastMyDmg) b.hits.clear(); // tran moi
            if (b.lastMyDmg >= 0 && my > b.lastMyDmg) {
                b.hits.addLast(my - b.lastMyDmg);
                while (b.hits.size() > samples.get()) b.hits.removeFirst();
            }
            b.lastMyDmg = my;
        }

        b.avgHit = manualHit.get() > 0 ? manualHit.get()
            : b.hits.stream().mapToDouble(Double::doubleValue).average().orElse(0);

        b.ready = b.avgHit > 0 && b.hp <= b.avgHit * (1.0 - safety.get() / 100.0);
    }

    // ten boss tu boss bar: bo (Boss), x/y, DMG, ky tu dac biet
    private static String cleanKey(String text) {
        String s = HP.matcher(text).replaceAll(" ");
        s = DMG.matcher(s).replaceAll(" ");
        s = s.replaceAll("(?i)\\(\\s*boss\\s*\\)", " ");
        s = s.replaceAll("[^\\p{L}\\p{N} ]", " ");
        return s.replaceAll("\\s+", " ").trim().toLowerCase();
    }

    private Entity findEntity(Boss b) {
        Entity best = null;
        double bestD = range.get();
        for (Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof net.minecraft.world.entity.Mob mob) || !mob.isAlive()) continue;
            if (e instanceof net.minecraft.world.entity.decoration.ArmorStand) continue;

            if (matchMode.get() == MatchMode.NAME) {
                String n = cleanKey(e.getName().getString());
                String cn = e.getCustomName() != null ? cleanKey(e.getCustomName().getString()) : "";
                boolean ok = (!b.key.isEmpty()) &&
                    ((!n.isEmpty() && (n.contains(b.key) || b.key.contains(n)))
                        || (!cn.isEmpty() && (cn.contains(b.key) || b.key.contains(cn))));
                if (!ok) continue;
            }

            double dist = mc.player.distanceTo(e);
            if (dist <= bestD) { bestD = dist; best = e; }
        }
        return best;
    }

    private void attack(Entity e) {
        if (mc.player.getAttackStrengthScale(0.5f) < minCooldown.get()) return;
        mc.gameMode.attack(mc.player, e);
        mc.player.connection.send(new ServerboundSwingPacket(InteractionHand.MAIN_HAND));
    }

    private Boss nearestTracked() {
        Boss best = null;
        for (Boss b : bosses.values()) if (b.hp >= 0 && (best == null || b.ready)) best = b;
        return best;
    }

    private static double parse(String num, String suffix) {
        double v = Double.parseDouble(num.replace(',', '.'));
        return switch (suffix.toLowerCase()) {
            case "k" -> v * 1_000;
            case "m" -> v * 1_000_000;
            case "b" -> v * 1_000_000_000;
            default -> v;
        };
    }
}
