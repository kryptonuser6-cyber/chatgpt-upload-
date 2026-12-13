package de.example.opsuc;

import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.predicate.entity.EntityPredicates;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.explosion.ExplosionImpl;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;

/**
 * Gemeinsame Basis von Auto Dtab und Auto Tripple (Crystal-PvP).
 *
 * Zuerst wird der Gegner mit dem Schwert hochgeschlagen, danach kommen die Crystals.
 * Eine Kombo besteht aus Runden. Jede Runde sucht einen Platz, setzt dort (falls nötig) Obsidian und sprengt darauf
 * eine feste Zahl Crystals. Zwischen zwei Runden folgt der Blick dem hochfliegenden Gegner.
 *
 * Grundsatz wie bei Auto Mace: Das Modul bewegt nur dein echtes Fadenkreuz und klickt erst, wenn es wirklich auf dem
 * Block bzw. Crystal liegt (siehe cast). Höchstens ein Klick pro Tick, normale Reichweite, nichts durch Wände.
 */
public abstract class CrystalCombo extends Feature {

    public final Setting.Slider targetRange = add(new Setting.Slider("Target range", 2, 5, 0.25, 4.5));
    public final Setting.Slider aimSpeed = add(new Setting.Slider("Aim speed", 1, 10, 0.5, 8));
    public final Setting.Toggle smooth = add(new Setting.Toggle("Smooth camera (own world, CentralPvP)", true));
    public final Setting.Slider clickDelay = add(new Setting.Slider("Delay between clicks (ticks)", 0, 6, 1, 1));
    public final Setting.Slider crystalDelay = add(new Setting.Slider("Delay before next crystal (ticks)", 0, 12, 1, 2));
    public final Setting.Slider cooldown = add(new Setting.Slider("Pause after combo (ticks)", 0, 100, 5, 20));
    public final Setting.Toggle fresh = add(new Setting.Toggle("Always place new obsidian", true));
    public final Setting.Toggle oneShot = add(new Setting.Toggle("Turn off after combo", false));
    public final Setting.Toggle totemSlot = add(new Setting.Toggle("Totem slot after combo", true));

    public final Setting.Page hitPage = add(new Setting.Page("Hit", "Knocks the enemy up with your sword before the crystals"));
    public final Setting.Toggle hitFirst = hitPage.add(new Setting.Toggle("Hit enemy up first", true));
    public final Setting.Slider hitCharge = hitPage.add(new Setting.Slider("Min. attack charge (%)", 0, 100, 5, 90));
    public final Setting.Slider hitDelay = hitPage.add(new Setting.Slider("Delay after hit (ticks)", 0, 10, 1, 2));

    public final Setting.Page safetyPage = add(new Setting.Page("Safety", "When a combo may start"));
    public final Setting.Toggle needTotem = safetyPage.add(new Setting.Toggle("Only with totem in hand", true));
    public final Setting.Slider minHealth = safetyPage.add(new Setting.Slider("Min. own health", 0, 20, 1, 8));
    public final Setting.Slider minDamage = safetyPage.add(new Setting.Slider("Min. crystal damage (before armor)", 0, 60, 2, 20));

    public final Setting.Toggle testLog = safetyPage.add(new Setting.Toggle("Write test log", false));

    /** Gemeinsame Datei beider Module: kalium-logs/combo-<Datum>.txt im Minecraft-Ordner. */
    private static final ComboLog LOG = new ComboLog(FabricLoader.getInstance().getGameDir().resolve("kalium-logs"));

    /** Einmal pro Tick für beide Module zusammen. */
    public static void logTick() { LOG.tick(); }

    private enum Phase { IDLE, OBSIDIAN, CRYSTAL, BREAK, FOLLOW, CHECK }

    /** Es läuft immer nur eine Kombo, auch wenn beide Module an sind. */
    private static CrystalCombo running;

    private final int[] rounds;
    private Phase phase = Phase.IDLE;
    private int round, left, wait, phaseTicks, pause, retries, prevSlot = -1, lastCrystal = -1;
    private PlayerEntity target;
    /** Der Schlag, der den Gegner hochschlägt, steht noch aus. */
    private boolean hitPending;
    private BlockPos base;
    /** Punkt, zu dem das Fadenkreuz gerade gezogen wird. */
    private Vec3d aim;
    private long lastFrame;
    private final AimSmooth smoothYaw = new AimSmooth(), smoothPitch = new AimSmooth();
    /** Letzter Zielpunkt: Beim Wechsel zwischen zwei Schritten fährt die weiche Kamera dorthin weiter, statt stehen zu bleiben. */
    private Vec3d lastAim;
    /** Ein Tick mehr fürs Zielen, wenn die Kamera weich fährt. */
    private int aimTicks;
    /** Bewegung des Gegners pro Tick (für die Frage, wo er landet). */
    private Vec3d lastPos, velocity = Vec3d.ZERO;
    private int blocked, rebases;
    private boolean walking;

    // ---- Muster: alle Zeiten in Ticks nach dem ersten Hit, immer gleich
    /** Platz wählen, Explosion und Schlag in der Luft. 11 = der erste Hit schützt den Gegner 10 Ticks lang. */
    private static final int T_CHOOSE = 2, T_POP = 7, T_HIT = 11;
    private int clock, t0, lastPop, inRange;
    /** Letzter Schlag, und wann der erste der beiden unteren Crystals gesprengt wird (beides in clock-Ticks). */
    private int lastStrike, popAt;
    /** Wie oft der Gegner in dieser Kombo wirklich gepoppt ist, Zusatz-Crystals und Platzwechsel für den letzten. */
    private int pops, extras, moves;

    /** Der Server meldet: Bei diesem Spieler hat ein Totem ausgelöst. */
    public static void onPop(Entity e) {
        if (running == null || e != running.target) return;
        running.pops++;
        running.log("Totem ausgelöst", "Pop " + running.pops);
    }

    /** Der Schlag in der Luft kam an. */
    private boolean airDone;
    /** Beginn der laufenden Unverwundbarkeit und ob darin schon ein Crystal getroffen hat. */
    private int full;
    private boolean big, planRun, sprintHit;

    /** Treffer gemerkt: Nur ein Treffer außerhalb der Schutzzeit startet sie neu, ein stärkerer darin schlägt nur durch. */
    private void struck(boolean crystal) {
        if (clock - full >= 10) { full = clock; big = crystal; } else if (crystal) big = true;
    }

    private boolean protectionOver() { return clock - full >= 11; }

    /** @param rounds Crystals pro Runde, z. B. {2} = Double Tap, {1, 2} = einer zum Hochschleudern, dann Double Tap. */
    protected CrystalCombo(String name, String description, int... rounds) {
        super(name, description, Tab.COMBAT, true);
        this.rounds = rounds;
    }

    /** Festes Muster mit vorausberechnetem Platz (siehe ComboSim) und Timing nach der Unverwundbarkeit. */
    protected boolean pattern() { return false; }

    /** Soll der Gegner zwischen den Runden in der Luft geschlagen werden? */
    protected boolean hitInAir() { return false; }

    /** Waagerechter Abstand, aus dem der erste Hit des Musters kommt. */
    protected double hitDistance() { return 3; }

    /** Erster Schlag: Sprint-Hit mit dem Totem statt Schwertschlag. */
    protected boolean totemSprintHit() { return false; }

    /** Darf das Modul selbst zum Gegner laufen? Entfernung in Blöcken, 0 = nie. */
    protected double walkRange() { return 0; }

    /** Mindestabstand des ersten Obsidians zum Gegner im Muster, waagerecht in Blöcken. */
    protected double obsidianGap() { return 0; }

    /** Zielst du selbst? Dann bewegt das Modul die Kamera nie und klickt nur, was schon unter deinem Fadenkreuz liegt. */
    protected boolean ownAim() { return false; }

    /** Läuft gerade eine Kombo? Andere Module lassen Blick und Slot dann in Ruhe. */
    public static boolean active() { return running != null; }

    // ------------------------------------------------------------------ Ablauf

    public void tick(MinecraftClient mc) {
        ClientPlayerEntity p = mc.player;
        if (enabled && phase == Phase.IDLE && running == null && pause <= 0 && p != null && p.isAlive() && mc.world != null && mc.currentScreen == null
                && ++hintTicks >= 40) {
            hintTicks = 0;
            String why = whyNot(mc, p);
            if (why != null) p.sendMessage(Text.literal("[Kalium] " + name + ": " + why), true);
        }
        if (!enabled || p == null || !p.isAlive() || mc.world == null || mc.interactionManager == null
                || !OpSucClient.hosting(mc) || OpSucClient.onPvpServer(mc) || OpSucClient.FREECAM.enabled) { stop(p); return; }
        clock++;
        if (pause > 0) pause--;
        if (phase == Phase.IDLE) {
            if (pause > 0 || running != null || mc.currentScreen != null || p.isUsingItem()) return;
            start(mc, p);
            return;
        }
        if (mc.currentScreen != null || !valid(p, target) || p.distanceTo(target) > Math.max(targetRange.get(), walkRange()) + 6
                || ++phaseTicks > (ownAim() ? 60 : phase == Phase.FOLLOW && walkRange() > 0 ? 140 : 30)) {
            log("Abbruch", mc.currentScreen != null ? "Menü offen" : !valid(p, target) ? "Ziel nicht mehr gültig (tot, weg oder Freund)"
                    : phaseTicks > 30 ? "Zeitlimit in Schritt " + phase : "Ziel zu weit weg");
            finish(p);
            return;
        }
        Vec3d pos = new Vec3d(target.getX(), target.getY(), target.getZ());
        velocity = lastPos == null ? Vec3d.ZERO : pos.subtract(lastPos);
        lastPos = pos;
        if (p.isUsingItem()) return;
        if (wait > 0) wait--;
        if (phase != Phase.FOLLOW && pattern() && planRun) walk(mc, p, 1.0, false);
        if (pattern() && round > 0 && left == 1 && (phase == Phase.CRYSTAL || phase == Phase.BREAK)) relocate(mc, p);
        switch (phase) {
            case CHECK -> check(mc, p);
            case OBSIDIAN -> placeObsidian(mc, p);
            case CRYSTAL -> placeCrystal(mc, p);
            case BREAK -> breakCrystal(mc, p);
            case FOLLOW -> follow(mc, p);
            default -> { }
        }
    }

    private int hintTicks;

    /** Warum startet gerade keine Kombo? Nur wenn jemand in der Nähe ist, null = nichts zu melden. */
    private String whyNot(MinecraftClient mc, ClientPlayerEntity p) {
        PlayerEntity t = Friends.playerNear(mc, 12, false);
        if (t == null) return null;
        if (!OpSucClient.hosting(mc) || OpSucClient.onPvpServer(mc)) return "not available on this server";
        if (OpSucClient.FREECAM.enabled) return "turn off Freecam first";
        PlayerEntity ok = null;
        double range = Math.max(targetRange.get(), walkRange());
        for (PlayerEntity e : mc.world.getPlayers()) if (valid(p, e) && (ok == null || p.distanceTo(e) < p.distanceTo(ok))) ok = e;
        if (ok == null || p.distanceTo(ok) > 12) {
            String n = t.getName().getString();
            return Friends.is(t) ? n + " is on your friends list" : null;
        }
        if (p.getHealth() + p.getAbsorptionAmount() < minHealth.get()) return "your health is too low";
        if (needTotem.get() && !p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING) && !p.getMainHandStack().isOf(Items.TOTEM_OF_UNDYING)) return "hold a totem";
        int total = 0;
        for (int r : rounds) total += r;
        if (count(p.getInventory(), Items.END_CRYSTAL) < total) return "needs " + total + " end crystals in the hotbar";
        if (find(p.getInventory(), Items.OBSIDIAN) < 0) return "needs obsidian in the hotbar";
        if (p.distanceTo(ok) > range) return ok.getName().getString() + " is too far away";
        if (!p.canSee(ok)) return "no line of sight";
        return walkRange() > 0 || ownAim() ? null : "no free spot, or enemy out of hit range";
    }

    private void start(MinecraftClient mc, ClientPlayerEntity p) {
        if (p.getHealth() + p.getAbsorptionAmount() < minHealth.get()) return;
        if (needTotem.get() && !p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING) && !p.getMainHandStack().isOf(Items.TOTEM_OF_UNDYING)) return;
        PlayerInventory inv = p.getInventory();
        int total = 0;
        for (int r : rounds) total += r;
        if (count(inv, Items.END_CRYSTAL) < total) return;
        PlayerEntity best = null;
        boolean walk = walkRange() > 0;
        double bestD = Math.max(targetRange.get(), walkRange());
        for (PlayerEntity t : mc.world.getPlayers()) {
            if (!valid(p, t) || !p.canSee(t)) continue;
            if (!walk && hitFirst.get() && !inHitRange(p, t)) continue;                // erst starten, wenn der Schlag auch ankommt
            if (ownAim() && hitFirst.get() && !(cast(mc, p, p.getRotationVec(1f)) instanceof EntityHitResult h && h.getEntity() == t)) continue;
            double d = p.distanceTo(t);
            if (d <= bestD) { bestD = d; best = t; }
        }
        if (best == null) return;
        target = best;
        lastPos = null;
        velocity = Vec3d.ZERO;
        boolean aimed = ownAim() && hitFirst.get();                           // Platz ergibt sich nach dem Hit aus deinem Fadenkreuz
        BlockPos b = walk || aimed ? null : chooseBase(mc, p, best);
        if (b == null && !walk && !aimed) { target = null; pause = 3; return; }                  // gerade kein Platz: kurz warten statt jeden Tick suchen
        running = this;
        aimTicks = smooth.get() && !ownAim() && OpSucClient.ownWorldOrCentral(mc) ? 1 : 0;
        lastAim = null;
        smoothYaw.reset();
        smoothPitch.reset();
        prevSlot = inv.getSelectedSlot();
        round = 0;
        retries = 0;
        rebases = 0;
        wait = 0;
        full = clock - 100;
        big = false;
        inRange = 0;
        planRun = false;
        airDone = false;
        popAt = 0;
        pops = extras = moves = 0;
        hitPending = hitFirst.get();
        if (testLog.get()) {
            LOG.gap();
            ServerInfo server = mc.getCurrentServerEntry();
            log("Kombo gestartet", name + "   Ziel: " + best.getName().getString() + String.format(Locale.ROOT, " (%.1f Blöcke)", p.distanceTo(best))
                    + "   Ping: du " + ping(mc, p) + " ms, Ziel " + ping(mc, best) + " ms   Server: " + (server == null ? "eigene Welt" : server.address));
        }
        if (hitPending || b == null) go(Phase.FOLLOW); else beginRound(mc, b);
    }

    private void beginRound(MinecraftClient mc, BlockPos b) {
        base = b;
        left = rounds[round];
        go(isBase(mc.world.getBlockState(b)) ? Phase.CRYSTAL : Phase.OBSIDIAN);
        aim = phase == Phase.CRYSTAL ? facePoint(mc, mc.player, b) : placePoint(mc, mc.player, b);      // sofort hinschauen
    }

    private void go(Phase next) {
        phase = next;
        phaseTicks = 0;
        blocked = 0;
        aim = null;
        if (next == Phase.IDLE || (next != Phase.FOLLOW && !(pattern() && planRun))) stopWalking();
    }

    /**
     * Der Platz ist zu (z. B. ist der Gegner auf dem Obsidian gelandet) oder nicht mehr erreichbar: nach kurzem Warten
     * mit den übrigen Crystals auf einen anderen Platz ausweichen.
     */
    private void evade(MinecraftClient mc, ClientPlayerEntity p) {
        if (ownAim()) return;                                                 // du zielst: einfach warten
        if (++blocked < 3) return;
        blocked = 0;
        BlockPos b = chooseBase(mc, p, target);
        if (b == null || b.equals(base)) return;                              // noch nichts frei: weiter versuchen
        if (++rebases > 4) { finish(p); return; }
        base = b;
        planRun = false;
        go(isBase(mc.world.getBlockState(b)) ? Phase.CRYSTAL : Phase.OBSIDIAN);
    }

    private void placeObsidian(MinecraftClient mc, ClientPlayerEntity p) {
        if (isBase(mc.world.getBlockState(base))) { go(Phase.CRYSTAL); return; }
        int slot = find(p.getInventory(), Items.OBSIDIAN);
        if (slot < 0) { finish(p); return; }
        p.getInventory().setSelectedSlot(slot);
        if (ownAim()) {                                                       // immer der Platz, auf den du gerade schaust
            BlockPos b = lookedAt(mc, p, target);
            if (b == null) return;
            base = b;
            if (isBase(mc.world.getBlockState(b))) { go(Phase.CRYSTAL); return; }
        }
        aim = placePoint(mc, p, base);
        if (aim == null || !mc.world.doesNotIntersectEntities(null, VoxelShapes.fullCube().offset(base))) { evade(mc, p); return; }
        if (wait > 0) return;
        if (cast(mc, p, p.getRotationVec(1f)) instanceof BlockHitResult hit && putsAt(mc, hit, base)) {
            int before = count(p.getInventory(), Items.OBSIDIAN);
            mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
            p.swingHand(Hand.MAIN_HAND);
            logBlock(mc, p, before);
            wait = clickDelay.getInt();
            go(Phase.CRYSTAL);
            aim = facePoint(mc, p, base);
        }
    }

    private void placeCrystal(MinecraftClient mc, ClientPlayerEntity p) {
        EndCrystalEntity there = crystalOn(mc, base);
        if (there != null) {
            if (there.getId() != lastCrystal) go(Phase.BREAK);               // steht schon einer: gleich sprengen
            return;                                                           // der gesprengte ist beim Client noch nicht weg
        }
        int slot = find(p.getInventory(), Items.END_CRYSTAL);
        if (slot < 0) { finish(p); return; }
        p.getInventory().setSelectedSlot(slot);
        if (!isBase(mc.world.getBlockState(base))) {                          // stand schon da und ist wieder weg: vom Server abgelehnt
            if (phaseTicks > 2) refused(p, "obsidian");
            return;
        }
        aim = facePoint(mc, p, base);
        if (aim == null || !crystalFits(mc, base)) { evade(mc, p); return; }
        if (wait > 0) return;
        if (cast(mc, p, p.getRotationVec(1f)) instanceof BlockHitResult hit && hit.getBlockPos().equals(base)) {
            mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
            p.swingHand(Hand.MAIN_HAND);
            if (testLog.get()) {
                BlockPos at = base;
                int old = lastCrystal;
                tried = at;
                log("Crystal gesetzt", at.toShortString());
                LOG.watch("Crystal", rtt(mc, p) + 10, "NICHT ERSCHIENEN", () -> {
                    EndCrystalEntity c = mc.world == null ? null : crystalOn(mc, at);
                    return c != null && c.getId() != old ? "angenommen, steht da" : null;
                });
            }
            wait = clickDelay.getInt();
            go(Phase.BREAK);
        }
    }

    private void breakCrystal(MinecraftClient mc, ClientPlayerEntity p) {
        EndCrystalEntity c = crystalOn(mc, base);
        if (c == null || c.getId() == lastCrystal) {
            aim = Vec3d.ofCenter(base).add(0, 1.0, 0);                        // Crystal ist noch unterwegs: schon mal hinschauen
            if (!isBase(mc.world.getBlockState(base)) && phaseTicks > 2) { refused(p, "obsidian"); return; }
            if (phaseTicks > 12) {                                            // kam nicht an: höchstens einmal neu setzen
                if (++retries > 1) refused(p, "crystal"); else go(Phase.CRYSTAL);
            }
            return;
        }
        aim = crystalPoint(mc, p, c);
        if ((aim == null && !ownAim()) || wait > 0) return;
        if (pattern()) {
            if (round == 0 && hitFirst.get() && clock < t0 + T_POP) return;   // immer im selben Takt sprengen
            if (round > 0 && clock < popAt) return;                           // sonst fliegt er weg, bevor der nächste zählt
        }
        if ((pattern() || rounds.length > 1) && big && !protectionOver()) return;     // würde sonst wirkungslos verpuffen
        if (!(cast(mc, p, p.getRotationVec(1f)) instanceof EntityHitResult hit) || hit.getEntity() != c) return;
        mc.interactionManager.attackEntity(p, c);
        p.swingHand(Hand.MAIN_HAND);
        lastCrystal = c.getId();
        if (testLog.get()) {
            log("Crystal gesprengt", String.format(Locale.ROOT, "Gegner %.1f Blöcke davon entfernt", Math.sqrt(target.squaredDistanceTo(c))));
            LOG.watch("Explosion", rtt(mc, p) + 10, "KEINE (Crystal steht noch)", () -> c.isRemoved() ? "angenommen, Crystal ist weg" : null);
        }
        lastPop = clock;
        struck(true);
        if (--left > 0) {
            wait = pattern() ? 0 : crystalDelay.getInt();
            go(Phase.CRYSTAL);
        } else if (++round < rounds.length) {
            wait = 0;
            hitPending = hitInAir();
            planRun = false;
            airDone = false;
            popAt = 0;
            go(Phase.FOLLOW);
        } else if (pattern()) go(Phase.CHECK); else finish(p);
    }

    /** Den Gegner anschauen, ggf. schlagen und hinlaufen, dann einen Platz unter bzw. direkt neben ihm suchen. */
    private void follow(MinecraftClient mc, ClientPlayerEntity p) {
        aim = target.getBoundingBox().getCenter();
        if (hitPending) {
            if (round == 0) firstHit(mc, p); else airHit(mc, p);
            if (hitPending || !pattern()) return;
        }
        if (pattern() && round == 0 && hitFirst.get()) {
            // nach dem ersten Hit: dranbleiben, zwei Ticks die Flugbahn messen, dann den berechneten Platz nehmen
            if (clock < t0 + T_CHOOSE) { walk(mc, p, 1.0, false); return; }
            if (clock == t0 + T_CHOOSE) {
                BlockPos b = plan(mc, p, false);
                if (b != null) { beginRound(mc, b); return; }
            }
        }
        if (wait > 0) return;
        if (pattern() && round > 0 && left() == 2 && phaseTicks < 7) {
            // erst mit einem wirklich guten Platz zufrieden sein, nach ein paar Ticks mit dem besten
            BlockPos b = planPair(mc, p, phaseTicks < 3 ? enough() : Math.max(20, minDamage.get()));
            if (b != null) beginRound(mc, b); else walk(mc, p, 1.0, true);
            return;
        }
        BlockPos b = chooseBase(mc, p, target);
        // zweiter Platz im Muster: erst kurz nachlaufen, wenn das Obsidian sonst zu weit neben dem Gegner läge
        if (b != null && pattern() && round > 0 && phaseTicks < 6
                && Math.hypot(b.getX() + 0.5 - foeAt.x, b.getZ() + 0.5 - foeAt.z) > 1.6) { walk(mc, p, 1.0, false); return; }
        if (b != null) beginRound(mc, b); else walk(mc, p, 1.5, true);
    }

    /** Crystals der Runde, die gerade dran ist. */
    private int left() { return round < rounds.length ? rounds[round] : 0; }

    /** Hit, der die Kombo startet. Im Muster immer aus demselben Abstand und nur, wenn der Platz dafür taugt. */
    private void firstHit(MinecraftClient mc, ClientPlayerEntity p) {
        PlayerInventory inv = p.getInventory();
        int slot = totemSprintHit() ? find(inv, Items.TOTEM_OF_UNDYING) : -1;
        if (slot < 0) slot = weapon(inv);
        if (slot >= 0) inv.setSelectedSlot(slot);
        boolean near = !pattern() || Math.hypot(target.getX() - p.getX(), target.getZ() - p.getZ()) <= hitDistance()
                || (phaseTicks > 40 && inHitRange(p, target));                // kommt nicht näher ran (Stufe, Kante): dann eben von hier
        if (!near) { walk(mc, p, 0.8, true); return; }
        if (pattern()) {
            inRange++;
            if (inRange == 1) {
                // Normaler Hit oder Sprint-Hit: was hier (Rüstung, Gelände) den sichereren Luft-Hit ergibt
                boolean strong = netherite(target) >= 0.3;
                double[] s = new double[2];
                for (int i = 0; i < 2; i++) { sprintHit = i == 1; s[i] = plan(mc, p, true) == null ? 0 : planSafety; }
                sprintHit = totemSprintHit() && (Math.abs(s[1] - s[0]) < 0.1 ? strong : s[1] > s[0]);
            }
            if (Math.abs(velocity.y) > 0.01 && inRange < 15) { walk(mc, p, 0.8, true); return; }     // nur am Boden hebt ihn der Hit an
            if (p.getAttackCooldownProgress(0.5f) < hitCharge.get() / 100.0) { walk(mc, p, 0.8, true); return; }
            if (sprintHit != p.isSprinting() && inRange < 20) {
                if (sprintHit) walk(mc, p, 0.3, false); else { stopWalking(); p.setSprinting(false); }
                return;
            }
        } else if (p.getAttackCooldownProgress(0.5f) < hitCharge.get() / 100.0) return;
        if (strike(mc, p)) {
            t0 = clock;
            wait = pattern() ? 0 : hitDelay.getInt();
        } else if (pattern()) walk(mc, p, 0.8, false);
    }

    /** Schlag in der Luft: sobald der Schutz des ersten Hits abgelaufen ist. Kommt er nicht zustande, geht es ohne weiter. */
    private void airHit(MinecraftClient mc, ClientPlayerEntity p) {
        int sword = weapon(p.getInventory());
        if (sword >= 0) p.getInventory().setSelectedSlot(sword);
        int from = Math.max(full + T_HIT, lastPop + 1);                       // kam der Crystal zu spät, zählt der Schutz ab ihm
        if (clock > from + (ownAim() ? 20 : ComboSim.WINDOW + 2)) { hitPending = false; phaseTicks = 0; return; }
        walk(mc, p, 1.0, true);
        if (clock >= from - 1 && !ownAim()) p.setSprinting(false);                         // normaler Hit: ein Sprint-Hit würde ihn von den Crystals wegschieben
        if (clock >= from && protectionOver() && strike(mc, p)) airDone = true;
    }

    private boolean strike(MinecraftClient mc, ClientPlayerEntity p) {
        if (!(cast(mc, p, p.getRotationVec(1f)) instanceof EntityHitResult h) || h.getEntity() != target) return false;
        int hurt = target.hurtTime;
        mc.interactionManager.attackEntity(p, target);
        p.swingHand(Hand.MAIN_HAND);
        if (testLog.get()) {
            PlayerEntity t = target;
            int[] last = {hurt};
            log(round == 0 ? "Hit" : "Luft-Hit", "geschlagen mit " + p.getMainHandStack().getName().getString() + (p.isSprinting() ? " (Sprint)" : ""));
            LOG.watch(round == 0 ? "Hit" : "Luft-Hit", rtt(mc, p) + 8, "KEINE WIRKUNG gesehen", () -> {
                boolean red = t.hurtTime > last[0];                           // wird neu rot
                last[0] = t.hurtTime;
                return red ? "angenommen, Gegner wurde getroffen" : null;
            });
        }
        struck(false);
        lastStrike = clock;
        hitPending = false;
        phaseTicks = 0;
        return true;
    }

    // ------------------------------------------------------------------ Vorausberechnung (Muster)

    private double planSafety;

    /**
     * Sicherster Platz für den ersten Crystal, damit der Schlag in der Luft ankommt. preview = vor dem ersten Hit
     * (Rückstoß wird nur angenommen). Setzt planSafety (0 bis 1) und planRun (dabei weiterlaufen oder stehen bleiben).
     */
    private BlockPos plan(MinecraftClient mc, ClientPlayerEntity p, boolean preview) {
        ComboSim.minGap = obsidianGap();
        BlockPos b = planNow(mc, p, preview);
        if (b != null || ComboSim.minGap <= 0) return b;
        ComboSim.minGap = 0;                                                  // mit Abstand geht hier nichts (Wand, Kante): dann näher dran
        return planNow(mc, p, preview);
    }

    private BlockPos planNow(MinecraftClient mc, ClientPlayerEntity p, boolean preview) {
        ComboSim.Plan g = new ComboSim.Plan();
        int since = preview ? 0 : clock - t0;
        g.place = (preview ? T_CHOOSE + 1 : 1) + aimTicks;
        g.crystal = g.place + 1;
        g.pop = T_POP - since;
        g.hit = T_HIT - since;
        g.lagMe = Math.round(ping(mc, p) / 50f);
        g.lagT = Math.round((ping(mc, p) + ping(mc, target)) / 50f) + 2;      // + geglättete Anzeige anderer Spieler
        g.ahead = Math.round(ping(mc, p) / 50f) + 2;
        g.resMe = blast(p);
        g.resT = blast(target);
        g.floorMe = ground(mc, p, p.getX(), p.getY(), p.getZ());
        g.floorT = ground(mc, p, target.getX(), target.getY(), target.getZ());
        Vec3d v = p.getVelocity();
        ComboSim.Body me = new ComboSim.Body(p.getX(), p.getY(), p.getZ(), v.x, v.y, v.z);
        boolean moving = !preview && velocity.length() > 0.08;
        ComboSim.Body t = moving
                ? new ComboSim.Body(target.getX(), target.getY(), target.getZ(), velocity.x * 0.91, (velocity.y - 0.08) * 0.98, velocity.z * 0.91)
                : new ComboSim.Body(target.getX(), target.getY(), target.getZ(), 0, 0, 0);
        if (!moving) {                                                        // Rückstoß noch nicht zu sehen: nach Formel ansetzen
            double dx = target.getX() - p.getX(), dz = target.getZ() - p.getZ(), d = Math.max(1e-3, Math.hypot(dx, dz));
            double[] kick = ComboSim.knock(dx / d, dz / d, sprintHit, netherite(target));
            g.kx = kick[0]; g.ky = kick[1]; g.kz = kick[2];
            g.knockAt = Math.max(1, g.lagT + 1 - since);
        }
        int cx = MathHelper.floor(target.getX()), cy = MathHelper.floor(g.floorT + 0.01), cz = MathHelper.floor(target.getZ());
        g.land = land(mc, p);
        double need = raw(target, MathHelper.clamp(target.getHealth() + target.getAbsorptionAmount(), 1, 40));
        Vec3d dir = towards(p, target);
        BlockPos best = null;
        double bestS = 0, bestSafe = 0;
        boolean bestRun = false;
        for (int x = cx - 4; x <= cx + 4; x++) for (int z = cz - 4; z <= cz + 4; z++) {
            // nur direkt neben dem Gegner und im Blickfeld: die Kamera dreht sich nie von ihm weg
            if (!ComboSim.beside(p.getX(), p.getZ(), target.getX() + velocity.x, target.getZ() + velocity.z, dir.x, dir.z, x, z)) continue;
            for (int y = cy + 2; y >= cy - 3; y--) {                          // auch Stufen höher oder tiefer
                BlockPos b = new BlockPos(x, y, z);
                if (!mc.world.getBlockState(b).isReplaceable()) break;
                if (!clickable(mc, b.down())) continue;
                if (!mc.world.isAir(b.up())) break;
                for (int run = 0; run < 2; run++) {
                    g.run = run == 0;
                    double safe = ComboSim.safety(me, t, g, x, y, z), s = safe * (0.6 + 0.4 * Math.min(1, g.dmg / need));     // er soll dabei auch poppen
                    if (s <= bestS) continue;
                    if (!preview && (!mc.world.doesNotIntersectEntities(null, VoxelShapes.fullCube().offset(b)) || placePoint(mc, p, b) == null)) continue;
                    bestS = s;
                    best = b;
                    bestSafe = safe;
                    bestRun = g.run;
                }
                break;
            }
        }
        planSafety = bestSafe;
        planRun = !preview && best != null && bestRun;
        return best;
    }

    /** Ausgangslage für die unteren Crystals: du, der Gegner (dort, wo er beim Server ist, wenn dein Klick ankommt) und das Gelände. */
    private final class Scene {
        final ComboSim.Plan g = new ComboSim.Plan();
        final ComboSim.Body me, t;
        final int rtt, click, free;

        Scene(MinecraftClient mc, ClientPlayerEntity p) {
            rtt = rtt(mc, p);
            click = Math.max(1, clickDelay.getInt());
            free = full + 11 - clock;
            int foe = Math.max(1, Math.round(ping(mc, target) / 50f));
            g.place = 1 + aimTicks;
            g.crystal = g.place + click;
            g.lagMe = rtt;
            g.lagT = foe;
            g.resMe = blast(p);
            g.resT = blast(target);
            g.floorMe = ground(mc, p, p.getX(), p.getY(), p.getZ());
            g.floorT = ground(mc, p, target.getX(), target.getY(), target.getZ());
            g.land = land(mc, p);
            Vec3d v = p.getVelocity();
            me = new ComboSim.Body(p.getX(), p.getY(), p.getZ(), v.x, v.y, v.z);
            t = new ComboSim.Body(target.getX(), target.getY(), target.getZ(), velocity.x * 0.91, (velocity.y - 0.08) * 0.98, velocity.z * 0.91);
            Vec3d dir = towards(p, target);
            int ahead = Math.round(ping(mc, p) / 50f) + 2;
            int knock = airDone ? ahead + foe - (clock - lastStrike) : 0, boom = base != null ? ahead + foe - (clock - lastPop) : 0;
            double kick = 0.4 * (1 - netherite(target));
            g.kx = dir.x * kick;
            g.kz = dir.z * kick;
            for (int i = 1; i <= ahead; i++) {                                // was schon passiert, aber noch nicht zu sehen ist
                if (i == knock) t.airKnock(g.kx, g.kz);
                if (i == boom) t.explode(base.getX() + 0.5, base.getY() + 1, base.getZ() + 0.5, 0.9, g.resT);
                t.step(g.land, g.floorT, 0, 0);
            }
            g.knockAt = Math.max(0, knock - ahead);
        }
    }

    private interface Rating { double of(int x, int y, int z); }

    /** Bester neuer Platz in Blickrichtung des Gegners, auf jeder Höhe, die du gerade anklicken kannst. */
    private BlockPos search(MinecraftClient mc, ClientPlayerEntity p, Scene s, double need, Rating rating) {
        Vec3d dir = towards(p, target);
        int cx = MathHelper.floor(s.t.x), cz = MathHelper.floor(s.t.z), cy = MathHelper.floor(p.getY() + 0.01);
        BlockPos best = null;
        double bestS = need;
        boolean bestRun = false;
        int bestPop = 0;
        for (int x = cx - 4; x <= cx + 4; x++) for (int z = cz - 4; z <= cz + 4; z++) {
            double ox = x + 0.5 - p.getX(), oz = z + 0.5 - p.getZ(), od = Math.hypot(ox, oz);
            if (od < 0.3 || od > 5.5 || (ox * dir.x + oz * dir.z) / od < VIEW) continue;      // Kamera bleibt beim Gegner
            for (int y = cy + 3; y >= cy - 4; y--) {
                BlockPos b = new BlockPos(x, y, z);
                if (!mc.world.getBlockState(b).isReplaceable() || !supported(mc, b) || !crystalFits(mc, b)) continue;
                for (int run = 0; run < 2; run++) {
                    s.g.run = run == 0;
                    double v = rating.of(x, y, z);
                    if (v <= bestS) continue;
                    if (!mc.world.doesNotIntersectEntities(null, VoxelShapes.fullCube().offset(b)) || placePoint(mc, p, b) == null) break;
                    bestS = v;
                    best = b;
                    bestRun = s.g.run;
                    bestPop = s.g.pop;
                }
            }
        }
        if (best != null) { planRun = bestRun; popAt = clock + bestPop; }
        rated = bestS;
        return best;
    }

    /** Bewertung des letzten Fundes von search. */
    private double rated;

    private static boolean supported(MinecraftClient mc, BlockPos b) {
        for (Direction d : Direction.values()) if (d != Direction.UP && clickable(mc, b.offset(d))) return true;
        return false;
    }

    /**
     * Platz für die beiden Crystals unter dem Gegner, bei dem auch der letzte noch genug Schaden macht. Der erste wird
     * dafür erst kurz vor Ende des Schutzes gesprengt (popAt), sonst fliegt der Gegner weg, bevor der letzte zählt.
     */
    private BlockPos planPair(MinecraftClient mc, ClientPlayerEntity p, double need) {
        Scene s = new Scene(mc, p);
        return search(mc, p, s, need, (x, y, z) -> ComboSim.bestPair(s.me, s.t, s.g, x, y, z, s.g.crystal + s.rtt, s.free, 2 * s.rtt + s.click));
    }

    /** Neuer Platz für einen einzelnen Crystal. */
    private BlockPos planLast(MinecraftClient mc, ClientPlayerEntity p, double need) {
        Scene s = new Scene(mc, p);
        s.g.pop = 0;
        int b = Math.max(s.free, s.g.crystal + s.rtt);
        return search(mc, p, s, need, (x, y, z) -> ComboSim.single(s.me, s.t, s.g, x, y, z, b));
    }

    /** Letzter Crystal: Ist der Gegner doch zu weit vom Obsidian weggeflogen, zieht der Bot mit neuem Obsidian hinterher. */
    private void relocate(MinecraftClient mc, ClientPlayerEntity p) {
        if (moves >= 3 || clock - lastPop < Math.max(2, Math.round(ping(mc, target) / 50f))) return;
        Scene s = new Scene(mc, p);
        boolean up = crystalOn(mc, base) instanceof EndCrystalEntity c && c.getId() != lastCrystal;
        s.g.place = 0;
        s.g.crystal = up || phase == Phase.BREAK ? 0 : 1;
        s.g.run = planRun;
        double now = ComboSim.single(s.me, s.t, s.g, base.getX(), base.getY(), base.getZ(), Math.max(1, Math.max(s.free, up ? 1 : s.rtt + 1)));
        if (now >= 0.9 * enough()) return;
        boolean run = planRun;
        BlockPos b = planLast(mc, p, now + 10);
        if (b == null) { planRun = run; return; }
        moves++;
        single(mc, p, b);
    }

    /** Einen einzelnen Crystal auf neuem Obsidian an diesem Platz beginnen. */
    private void single(MinecraftClient mc, ClientPlayerEntity p, BlockPos b) {
        base = b;
        left = 1;
        popAt = 0;
        retries = 0;
        go(Phase.OBSIDIAN);
        aim = placePoint(mc, p, b);
    }

    /** Nach dem letzten Crystal: Ist der Gegner wirklich so oft gepoppt wie geplant? Sonst kommt noch einer. */
    private void check(MinecraftClient mc, ClientPlayerEntity p) {
        int total = 0;
        for (int r : rounds) total += r;
        aim = target.getBoundingBox().getCenter();
        boolean danger = p.getHealth() + p.getAbsorptionAmount() < minHealth.get() && !p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING);
        if (pops >= total || extras >= 3 || danger || find(p.getInventory(), Items.END_CRYSTAL) < 0 || find(p.getInventory(), Items.OBSIDIAN) < 0) { finish(p); return; }
        walk(mc, p, 1.0, true);
        if (clock < lastPop + rtt(mc, p) + 3) return;                         // die Meldung vom Server ist noch unterwegs
        BlockPos b = planLast(mc, p, phaseTicks < 14 ? enough() : Math.max(20, minDamage.get()));
        if (b == null) return;
        extras++;
        moves = 0;
        single(mc, p, b);
    }

    private static int rtt(MinecraftClient mc, ClientPlayerEntity p) { return Math.max(1, MathHelper.ceil(ping(mc, p) / 50f)); }

    /** Explosionsschaden vor Rüstung, der den Gegner nach einem Totem (rund zehn Leben samt Absorption) wieder poppen lässt. */
    private double enough() { return Math.min(58, raw(target, 10)); }

    /** Wie viel Explosionsschaden braucht es vor Rüstung, damit hp Leben verloren gehen? Formeln von Minecraft. */
    private static double raw(PlayerEntity t, double hp) {
        double armor = t.getArmor(), tough = t.getAttributeValue(EntityAttributes.ARMOR_TOUGHNESS);
        int epf = 0;
        for (EquipmentSlot s : ARMOR) epf += Mace.level(t.getEquippedStack(s), "protection") + 2 * Mace.level(t.getEquippedStack(s), "blast_protection");
        double keep = 1 - Math.min(20, epf) / 25.0;
        for (double d = 10; d < 85; d++) {
            double a = MathHelper.clamp(armor - d / (2 + tough / 4), armor * 0.2, 20);
            if (d * (1 - a / 25) * keep >= hp) return d;
        }
        return 85;
    }

    /** Höhenkarte rund um den Gegner (21 mal 21 Spalten), für die Vorausberechnung auf unebenem Boden. */
    private ComboSim.Land land(MinecraftClient mc, ClientPlayerEntity p) {
        int x0 = MathHelper.floor(target.getX()) - 10, z0 = MathHelper.floor(target.getZ()) - 10;
        double a = ground(mc, p, p.getX(), p.getY(), p.getZ()), b = ground(mc, p, target.getX(), target.getY(), target.getZ());
        int hi = MathHelper.floor(Math.max(a, b)) + 4, lo = MathHelper.floor(Math.min(a, b)) - 5;
        double[][] h = new double[21][21];
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int x = 0; x < 21; x++) for (int z = 0; z < 21; z++) {
            int free = 0;
            double wall = Double.NaN, top = Double.NaN;
            for (int y = hi; y >= lo; y--) {
                m.set(x0 + x, y, z0 + z);
                var shape = mc.world.getBlockState(m).getCollisionShape(mc.world, m);
                if (shape.isEmpty()) { free++; continue; }
                double up = y + shape.getMax(Direction.Axis.Y);
                if (free >= 2) { top = up; break; }                           // hier passt ein Spieler drauf
                if (Double.isNaN(wall)) wall = up;
                free = 0;
            }
            h[x][z] = !Double.isNaN(top) ? top : !Double.isNaN(wall) ? wall : lo;
        }
        return (x, z) -> h[MathHelper.clamp(x - x0, 0, 20)][MathHelper.clamp(z - z0, 0, 20)];
    }

    /** Waagerechte Richtung zum Gegner; steht er fast über dir, zählt deine Blickrichtung. */
    private static Vec3d towards(ClientPlayerEntity p, PlayerEntity t) {
        double dx = t.getX() - p.getX(), dz = t.getZ() - p.getZ(), d = Math.hypot(dx, dz);
        if (d >= 0.6) return new Vec3d(dx / d, 0, dz / d);
        double yaw = Math.toRadians(p.getYaw());
        return new Vec3d(-Math.sin(yaw), 0, Math.cos(yaw));
    }

    private static int ping(MinecraftClient mc, PlayerEntity t) {
        if (mc.getNetworkHandler() == null) return 0;
        var e = mc.getNetworkHandler().getPlayerListEntry(t.getUuid());
        return e == null ? 0 : MathHelper.clamp(e.getLatency(), 0, 300);
    }

    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    /** Widerstand gegen Rückstoß: 0.1 pro Netherite-Teil. */
    private static double netherite(PlayerEntity t) {
        int n = 0;
        for (EquipmentSlot s : ARMOR) {
            var i = t.getEquippedStack(s);
            if (i.isOf(Items.NETHERITE_HELMET) || i.isOf(Items.NETHERITE_CHESTPLATE) || i.isOf(Items.NETHERITE_LEGGINGS) || i.isOf(Items.NETHERITE_BOOTS)) n++;
        }
        return n * 0.1;
    }

    /** Widerstand gegen Explosions-Rückstoß: 0.15 pro Stufe Blast Protection. */
    private static double blast(PlayerEntity t) {
        int n = 0;
        for (EquipmentSlot s : ARMOR) n += Mace.level(t.getEquippedStack(s), "blast_protection");
        return Math.min(1, n * 0.15);
    }

    /** Höhe des Bodens unter einem Punkt (höchstens acht Blöcke tiefer). */
    private static double ground(MinecraftClient mc, ClientPlayerEntity p, double x, double y, double z) {
        Vec3d from = new Vec3d(x, y + 0.1, z);
        BlockHitResult r = mc.world.raycast(new RaycastContext(from, from.add(0, -8, 0), RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, p));
        return r.getType() == HitResult.Type.MISS ? y - 8 : r.getPos().y;
    }

    // ------------------------------------------------------------------ Laufen

    /** Zum Gegner laufen (Vorwärts-Taste), bis er so nah ist. Nicht über Kanten; jump = einzelne Blöcke überspringen. */
    private void walk(MinecraftClient mc, ClientPlayerEntity p, double until, boolean jump) {
        double dx = target.getX() - p.getX(), dz = target.getZ() - p.getZ(), d = Math.hypot(dx, dz);
        // erst loslaufen, wenn die Kamera ungefähr zum Gegner zeigt, sonst geht es in die falsche Richtung
        float off = Math.abs(MathHelper.wrapDegrees((float) (MathHelper.atan2(dz, dx) * (180 / Math.PI)) - 90f - p.getYaw()));
        if (walkRange() <= 0 || d <= until || off > 50 || (p.isOnGround() && cliff(mc, p, dx / d, dz / d))) { stopWalking(); return; }
        mc.options.forwardKey.setPressed(true);
        walking = true;
        if (p.getHungerManager().getFoodLevel() > 6 && !p.isSneaking()) p.setSprinting(true);
        if (jump && p.horizontalCollision && p.isOnGround()) p.jump();
    }


    /** Geht es einen Block weiter vorn mehr als drei Blöcke runter? */
    private static boolean cliff(MinecraftClient mc, ClientPlayerEntity p, double nx, double nz) {
        Vec3d from = new Vec3d(p.getX() + nx, p.getY() + 0.5, p.getZ() + nz);
        return mc.world.raycast(new RaycastContext(from, from.add(0, -3.6, 0), RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, p)).getType() == HitResult.Type.MISS;
    }

    private void stopWalking() {
        if (walking) release(MinecraftClient.getInstance().options.forwardKey);
        walking = false;
    }

    /** Taste wieder auf das stellen, was du wirklich drückst. */
    private static void release(KeyBinding key) {
        MinecraftClient mc = MinecraftClient.getInstance();
        InputUtil.Key bound = KeyBindingHelper.getBoundKeyOf(key);
        key.setPressed(mc.currentScreen == null && bound.getCategory() == InputUtil.Type.KEYSYM
                && GLFW.glfwGetKey(mc.getWindow().getHandle(), bound.getCode()) == GLFW.GLFW_PRESS);
    }
    /** Schwert in der Hotbar, sonst Axt, sonst -1 (dann wird mit dem geschlagen, was in der Hand ist). */
    private static int weapon(PlayerInventory inv) {
        for (int i = 0; i < 9; i++) if (inv.getStack(i).isIn(ItemTags.SWORDS)) return i;
        for (int i = 0; i < 9; i++) if (inv.getStack(i).isIn(ItemTags.AXES)) return i;
        return -1;
    }

    private static boolean inHitRange(ClientPlayerEntity p, PlayerEntity t) {
        return Math.sqrt(t.getBoundingBox().squaredMagnitude(p.getEyePos())) <= p.getEntityInteractionRange();
    }

    private void log(String what, String text) {
        if (testLog.get()) LOG.add(what, text);
    }

    /** Platz, auf den zuletzt ein Crystal gesetzt wurde (nur fürs Protokoll). */
    private BlockPos tried;

    /**
     * Protokoll: Hat der Server das Obsidian angenommen? Sicherster Beweis ist ein Crystal darauf. Eine zurückgesetzte
     * Anzahl allein beweist nichts, denn auf Kit-Servern werden Blöcke sofort wieder aufgefüllt.
     */
    private void logBlock(MinecraftClient mc, ClientPlayerEntity p, int before) {
        if (!testLog.get()) return;
        BlockPos at = base;
        boolean used = count(p.getInventory(), Items.OBSIDIAN) < before;
        boolean[] back = {false};
        int[] left = {rtt(mc, p) + 14};
        log("Obsidian gesetzt", at.toShortString());
        LOG.watch("Obsidian", left[0] + 5, "unklar", () -> {
            if (mc.world == null || mc.player == null) return "Welt verlassen";
            if (crystalOn(mc, at) != null) return "angenommen, Crystal steht darauf";
            if (!isBase(mc.world.getBlockState(at))) return "ABGELEHNT, Block wieder weg";
            if (used && count(mc.player.getInventory(), Items.OBSIDIAN) >= before) back[0] = true;
            if (--left[0] > 0) return null;
            if (!back[0]) return "Block steht noch, Anzahl nicht zurückgesetzt";
            return at.equals(tried) ? "VERMUTLICH ABGELEHNT: Anzahl zurückgesetzt und kein Crystal erschienen"
                    : "unklar: Anzahl zurückgesetzt, aber kein Crystal darauf versucht";
        });
    }
    /** Der Server nimmt den Block oder Crystal nicht an: aufhören statt weiterklicken, und sagen warum. */
    private void refused(ClientPlayerEntity p, String what) {
        finish(p);
        pause = Math.max(pause, 100);
        p.sendMessage(Text.literal("[Kalium] " + name + ": server rejected the " + what + " here, combo stopped."), false);
    }

    /** Kombo zu Ende (oder abgebrochen): Totem-Slot bzw. vorherigen Slot wählen. */
    private void finish(ClientPlayerEntity p) {
        stop(p);
        pause = cooldown.getInt();
        if (oneShot.get()) {
            enabled = false;
            OpSucConfig.save(OpSucClient.FEATURES);
        }
    }

    private void stop(ClientPlayerEntity p) {
        if (phase == Phase.IDLE) return;
        int planned = 0;
        for (int r : rounds) planned += r;
        log("Kombo beendet", "Pops: " + pops + " von " + planned);
        if (p != null) {
            int totem = totemSlot.get() ? find(p.getInventory(), Items.TOTEM_OF_UNDYING) : -1;
            int slot = totem >= 0 ? totem : prevSlot;
            if (slot >= 0) p.getInventory().setSelectedSlot(slot);
        }
        go(Phase.IDLE);
        lastPos = null;
        prevSlot = -1;
        lastCrystal = -1;
        hitPending = false;
        target = null;
        base = null;
        if (running == this) running = null;
    }

    // ------------------------------------------------------------------ Blick

    /** Einmal pro Frame: das echte Fadenkreuz flüssig zum Zielpunkt ziehen (wie eine schnelle Mausbewegung). */
    public void frame(MinecraftClient mc) {
        long now = System.nanoTime();
        float dt = Math.min(0.1f, (now - lastFrame) / 1e9f);
        lastFrame = now;
        ClientPlayerEntity p = mc.player;
        if (ownAim() || phase == Phase.IDLE || p == null || mc.currentScreen != null) return;
        boolean soft = aimTicks > 0;
        if (aim != null) lastAim = aim;
        Vec3d to = soft ? lastAim : aim;
        if (to == null) return;
        Vec3d d = to.subtract(p.getEyePos());
        float yaw = (float) (MathHelper.atan2(d.z, d.x) * (180 / Math.PI)) - 90f;
        float pitch = (float) -(MathHelper.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)) * (180 / Math.PI));
        if (soft) {
            double speed = aimSpeed.get() * (pattern() ? 9.0 : 6.0);
            p.changeLookDirection(smoothYaw.step(MathHelper.wrapDegrees(yaw - p.getYaw()), speed, dt) / 0.15,
                    smoothPitch.step(pitch - p.getPitch(), speed, dt) / 0.15);
            return;
        }
        float k = 1f - (float) Math.exp(-aimSpeed.get() * (pattern() ? 10.0 : 5.0) * dt);
        p.changeLookDirection(MathHelper.wrapDegrees(yaw - p.getYaw()) * k / 0.15, (pitch - p.getPitch()) * k / 0.15);
    }

    /** Was würde ein Klick in diese Blickrichtung treffen? Gleiche Regeln wie das Fadenkreuz von Minecraft, null = nichts. */
    private static HitResult cast(MinecraftClient mc, ClientPlayerEntity p, Vec3d look) {
        double br = p.getBlockInteractionRange(), er = p.getEntityInteractionRange(), max = Math.max(br, er);
        Vec3d eye = p.getEyePos();
        BlockHitResult b = mc.world.raycast(new RaycastContext(eye, eye.add(look.multiply(max)),
                RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
        boolean block = b.getType() == HitResult.Type.BLOCK;
        double lim = block ? eye.distanceTo(b.getPos()) : max;
        EntityHitResult e = ProjectileUtil.raycast(p, eye, eye.add(look.multiply(lim)),
                p.getBoundingBox().stretch(look.multiply(lim)).expand(1.0), EntityPredicates.CAN_HIT, lim * lim);
        if (e != null) return eye.distanceTo(e.getPos()) <= er ? e : null;
        return block && lim <= br ? b : null;
    }

    private static HitResult castTo(MinecraftClient mc, ClientPlayerEntity p, Vec3d point) {
        return cast(mc, p, point.subtract(p.getEyePos()).normalize());
    }

    private static final double[][] SAMPLES = {{0, 0}, {0.3, 0}, {-0.3, 0}, {0, 0.3}, {0, -0.3}};

    /** Punkt auf einer Blockseite; i wählt eine von fünf Stellen (Mitte zuerst). */
    private static Vec3d onFace(BlockPos b, Direction side, int i) {
        double u = SAMPLES[i][0], v = SAMPLES[i][1];
        Vec3d c = Vec3d.ofCenter(b).add(side.getOffsetX() * 0.5, side.getOffsetY() * 0.5, side.getOffsetZ() * 0.5);
        return switch (side.getAxis()) {
            case X -> c.add(0, u, v);
            case Y -> c.add(u, 0, v);
            case Z -> c.add(u, v, 0);
        };
    }

    /** Setzt ein Klick auf diesen Treffer den Block genau nach pos? Ersetzbares (Gras, Schnee) wird direkt ersetzt. */
    private static boolean putsAt(MinecraftClient mc, BlockHitResult h, BlockPos pos) {
        if (mc.world.getBlockState(h.getBlockPos()).isReplaceable()) return h.getBlockPos().equals(pos);
        return h.getBlockPos().offset(h.getSide()).equals(pos) && clickable(mc, h.getBlockPos());
    }

    /** Sichtbarer Punkt auf einem Nachbarblock, dessen Anklicken genau an pos setzt. */
    private static Vec3d placePoint(MinecraftClient mc, ClientPlayerEntity p, BlockPos pos) {
        for (int i = 0; i < SAMPLES.length; i++) for (Direction d : Direction.values()) {
            BlockPos n = pos.offset(d);
            if (!clickable(mc, n)) continue;
            Vec3d at = onFace(n, d.getOpposite(), i);
            if (castTo(mc, p, at) instanceof BlockHitResult h && putsAt(mc, h, pos)) return at;
        }
        return null;
    }

    /** Sichtbarer Punkt auf dem Block selbst (die Seite ist egal, der Crystal kommt immer oben drauf). */
    private static Vec3d facePoint(MinecraftClient mc, ClientPlayerEntity p, BlockPos b) {
        for (int i = 0; i < SAMPLES.length; i++) for (Direction d : new Direction[]{Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST}) {
            Vec3d at = onFace(b, d, i);
            if (castTo(mc, p, at) instanceof BlockHitResult h && h.getBlockPos().equals(b)) return at;
        }
        return null;
    }

    private static Vec3d crystalPoint(MinecraftClient mc, ClientPlayerEntity p, Entity c) {
        Box b = c.getBoundingBox();
        Vec3d m = b.getCenter();
        if (castTo(mc, p, m) instanceof EntityHitResult h && h.getEntity() == c) return m;
        for (double s : new double[]{0.5, 0.85}) for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
            Vec3d at = m.add(x * s, y * s, z * s);                            // am Gegner vorbei, falls er davor steht
            if (castTo(mc, p, at) instanceof EntityHitResult h && h.getEntity() == c) return at;
        }
        return null;
    }

    // ------------------------------------------------------------------ Platzwahl

    /** Bester Platz für Obsidian + Crystal: viel Schaden am Gegner, wenig an dir, alles ohne Tricks erreichbar. */
    private BlockPos chooseBase(MinecraftClient mc, ClientPlayerEntity p, PlayerEntity t) {
        if (ownAim()) return lookedAt(mc, p, t);
        BlockPos b = scan(mc, p, t, !fresh.get());
        // alter Block nur als Notlösung, wenn länger kein neuer geht
        return b == null && fresh.get() && (phase == Phase.IDLE || phaseTicks > 8) ? scan(mc, p, t, true) : b;
    }

    /** Platz unter deinem Fadenkreuz: das Obsidian selbst oder das Feld, in das ein Rechtsklick den Block setzt. null = passt nicht. */
    private BlockPos lookedAt(MinecraftClient mc, ClientPlayerEntity p, PlayerEntity t) {
        if (!(cast(mc, p, p.getRotationVec(1f)) instanceof BlockHitResult h)) return null;
        BlockPos b = h.getBlockPos();
        if (!isBase(mc.world.getBlockState(b))) {
            if (!mc.world.getBlockState(b).isReplaceable()) b = b.offset(h.getSide());
            if (!mc.world.getBlockState(b).isReplaceable() || !putsAt(mc, h, b) || find(p.getInventory(), Items.OBSIDIAN) < 0
                    || !mc.world.doesNotIntersectEntities(null, VoxelShapes.fullCube().offset(b))) return null;
        }
        Vec3d boom = new Vec3d(b.getX() + 0.5, b.getY() + 1, b.getZ() + 0.5);
        return crystalFits(mc, b) && damage(boom, t, new Vec3d(t.getX(), t.getY(), t.getZ())) >= minDamage.get() ? b : null;
    }

    /** Kosinus des größten Winkels zwischen Gegner und Platz (65 Grad). */
    private static final double VIEW = Math.cos(Math.toRadians(65));
    /** Wo der Gegner bei der letzten Platzsuche erwartet wurde. */
    private Vec3d foeAt = Vec3d.ZERO;

    private BlockPos scan(MinecraftClient mc, ClientPlayerEntity p, PlayerEntity t, boolean allowReady) {
        boolean haveObs = find(p.getInventory(), Items.OBSIDIAN) >= 0;
        Vec3d eye = p.getEyePos();
        // im Muster zählt, wo der Gegner bei der Explosion ist (in etwa vier Ticks), nicht wo er jetzt ist
        Vec3d at = new Vec3d(t.getX(), t.getY(), t.getZ()), feet = at;
        if (pattern() && round > 0) {
            ComboSim.Body q = new ComboSim.Body(at.x, at.y, at.z, velocity.x * 0.91, (velocity.y - 0.08) * 0.98, velocity.z * 0.91);
            double floor = ground(mc, p, at.x, at.y, at.z);
            for (int i = 0; i < 4; i++) q.step(floor, 0, 0);
            feet = new Vec3d(q.x, q.y, q.z);
        }
        int cx = MathHelper.floor(feet.x), cy = MathHelper.floor(feet.y + 0.01), cz = MathHelper.floor(feet.z);
        foeAt = feet;
        Vec3d dir = towards(p, t);
        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int y = cy; y >= cy - 6; y--) for (int x = cx - 2; x <= cx + 2; x++) for (int z = cz - 2; z <= cz + 2; z++) {
            BlockPos b = new BlockPos(x, y, z);
            double ox = x + 0.5 - p.getX(), oz = z + 0.5 - p.getZ(), od = Math.hypot(ox, oz);
            if (od < 0.3 || (ox * dir.x + oz * dir.z) / od < VIEW) continue;  // neben oder hinter dir: dafür müsste sich die Kamera umdrehen
            // Crystal (2x2x2 um die Mitte) muss in normaler Schlagreichweite stehen
            Vec3d boom = new Vec3d(x + 0.5, y + 1, z + 0.5);
            Box cb = new Box(x - 0.5, y + 1, z - 0.5, x + 1.5, y + 3, z + 1.5);
            if (Math.sqrt(cb.squaredMagnitude(eye)) > p.getEntityInteractionRange() - 0.1) continue;
            BlockState st = mc.world.getBlockState(b);
            boolean ready = isBase(st);
            if (ready && !allowReady) continue;
            if (!ready && (!haveObs || !st.isReplaceable() || !mc.world.doesNotIntersectEntities(null, VoxelShapes.fullCube().offset(b)))) continue;
            if (!crystalFits(mc, b)) continue;
            double dmg = damage(boom, t, feet);
            if (dmg < minDamage.get()) continue;
            double score = dmg - 0.5 * damage(boom, p, new Vec3d(p.getX(), p.getY(), p.getZ())) + (ready ? 3 : 0);     // fertiger Block spart einen Klick
            if (landsOn(b, ready)) score -= 60;                               // dort steht er gleich im Weg: nur im Notfall
            if (score <= bestScore) continue;
            if ((ready ? facePoint(mc, p, b) : placePoint(mc, p, b)) == null) continue;
            if (!visible(mc, p, eye, boom.add(0, 1, 0))) continue;
            bestScore = score;
            best = b;
        }
        return best;
    }

    /** Fliegt oder fällt der Gegner in den nächsten Ticks dorthin, wo Obsidian oder Crystal stehen sollen? */
    private boolean landsOn(BlockPos b, boolean ready) {
        Box spot = new Box(b.getX(), ready ? b.getY() + 1 : b.getY(), b.getZ(), b.getX() + 1, b.getY() + 3, b.getZ() + 1);
        Box box = target.getBoundingBox();
        double floor = spot.minY, vx = velocity.x, vy = velocity.y, vz = velocity.z;
        if (Math.abs(vx) + Math.abs(vz) < 0.01 && box.minY <= floor + 0.01) return box.intersects(spot);      // steht
        for (int i = 0; i < 14; i++) {                                        // etwas länger als zwei Crystals brauchen
            double down = Math.max(vy, Math.min(0, floor - box.minY));
            box = box.offset(vx, down, vz);
            if (box.intersects(spot)) return true;
            vx *= 0.91;
            vz *= 0.91;
            vy = (vy - 0.08) * 0.98;
        }
        return false;
    }

    /** Schaden eines End Crystals (Stärke 6) vor Rüstung, nach der Formel von Minecraft. */
    private static double damage(Vec3d boom, Entity e, Vec3d feet) {
        double dist = feet.distanceTo(boom) / 12.0;
        if (dist >= 1) return 0;
        double impact = (1 - dist) * ExplosionImpl.calculateReceivedDamage(boom, e);
        return (impact * impact + impact) / 2 * 7 * 12 + 1;
    }

    private static boolean visible(MinecraftClient mc, ClientPlayerEntity p, Vec3d eye, Vec3d at) {
        return mc.world.raycast(new RaycastContext(eye, at, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p))
                .getType() == HitResult.Type.MISS;
    }

    private static boolean isBase(BlockState st) {
        return st.isOf(Blocks.OBSIDIAN) || st.isOf(Blocks.BEDROCK);
    }

    /** Fester Block, dessen Rechtsklick nichts anderes auslöst (Kisten, Betten, Anker ... werden nicht angeklickt). */
    private static boolean clickable(MinecraftClient mc, BlockPos n) {
        BlockState st = mc.world.getBlockState(n);
        return !st.isReplaceable() && !st.hasBlockEntity() && !st.isOf(Blocks.RESPAWN_ANCHOR) && (st.isFullCube(mc.world, n) || st.isOf(Blocks.FARMLAND) || st.isOf(Blocks.DIRT_PATH));
    }

    /** Wie Minecraft selbst: über dem Block Luft, und im Feld darüber (2 hoch) steht nichts. */
    private static boolean crystalFits(MinecraftClient mc, BlockPos b) {
        BlockPos up = b.up();
        if (!mc.world.isAir(up)) return false;
        Box free = new Box(up.getX(), up.getY(), up.getZ(), up.getX() + 1, up.getY() + 2, up.getZ() + 1);
        return mc.world.getOtherEntities(null, free, e -> !e.isSpectator()).isEmpty();
    }

    private static EndCrystalEntity crystalOn(MinecraftClient mc, BlockPos b) {
        Vec3d at = new Vec3d(b.getX() + 0.5, b.getY() + 1, b.getZ() + 0.5);
        for (EndCrystalEntity c : mc.world.getEntitiesByClass(EndCrystalEntity.class, new Box(b.up()), EndCrystalEntity::isAlive)) {
            if (c.squaredDistanceTo(at) < 0.1) return c;
        }
        return null;
    }

    // ------------------------------------------------------------------ Hilfen

    private static boolean valid(ClientPlayerEntity p, PlayerEntity t) {
        return t != null && t != p && t.isAlive() && !t.isRemoved() && !t.isSpectator() && !Friends.is(t);      // Kreativmodus zählt nicht: Die Angabe vom Server kann falsch sein
    }

    private static int find(PlayerInventory inv, Item item) {
        if (inv.getStack(inv.getSelectedSlot()).isOf(item)) return inv.getSelectedSlot();
        for (int i = 0; i < 9; i++) if (inv.getStack(i).isOf(item)) return i;
        return -1;
    }

    private static int count(PlayerInventory inv, Item item) {
        int n = 0;
        for (int i = 0; i < 9; i++) if (inv.getStack(i).isOf(item)) n += inv.getStack(i).getCount();
        return n;
    }
}
