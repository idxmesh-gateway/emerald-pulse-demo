// === [MESH-SEAM: SECTION 2 START — SIMULATION: SWEPT-CIRCLE COLLISION, SHARD COMBOS, WAVES AND PARTICLES] ===
// PSEUDO-BLUEPRINT:
//   - Immutable value types: Vec2, Entity (kind/pos/vel/radius/ttl), Shard, Particle, RenderSnapshot, InputState.
//   - Fixed-timestep accumulator (1/60s, max 5 catch-up, 250ms clamp, spiral reset + droppedTicks).
//   - Held-key set + edge-triggered latches (Space dash, P pause, R restart) immune to OS repeat.
//   - Swept-circle collision: sub-steps = clamp(ceil(maxDisplacement / minRadius), 1, 8).
//   - Dash: brief invulnerability window + cooldown meter; shard pickups feed decaying combo multiplier.
//   - Escalating waves: chasers (seek player) + ricocheting orbs (bounce off arena bounds).
//   - Particle burst events emitted into snapshot for renderer consumption.
//   - Single-writer simulation: only step() mutates state; publishes immutable RenderSnapshot.

package com.idxmesh.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Pure single-writer fixed-timestep simulation for Emerald Pulse.
 * Publishes immutable {@link RenderSnapshot} records consumed by the renderer.
 */
public final class GameEngine {

    // ---- Tunables ---------------------------------------------------------
    public static final double FIXED_DT = 1.0 / 60.0;
    public static final int MAX_CATCHUP_STEPS = 5;
    public static final double MAX_FRAME_DELTA = 0.250; // 250ms clamp

    public static final double ARENA_W = 960.0;
    public static final double ARENA_H = 640.0;

    private static final double PLAYER_RADIUS = 12.0;
    private static final double PLAYER_ACCEL = 2400.0;
    private static final double PLAYER_MAX_SPEED = 340.0;
    private static final double PLAYER_FRICTION = 0.86;

    private static final double DASH_SPEED = 900.0;
    private static final double DASH_DURATION = 0.14;
    private static final double DASH_INVULN = 0.22;
    private static final double DASH_COOLDOWN = 0.85;

    private static final double SHARD_RADIUS = 9.0;
    private static final double COMBO_DECAY = 2.4; // seconds to lose one combo step
    private static final int COMBO_MAX = 16;

    private static final double CHASER_RADIUS = 13.0;
    private static final double CHASER_BASE_SPEED = 92.0;
    private static final double ORB_RADIUS = 11.0;
    private static final double ORB_BASE_SPEED = 150.0;

    private static final int MAX_PARTICLES = 900;

    // ---- Enums ------------------------------------------------------------
    public enum EntityKind { CHASER, ORB }
    public enum GamePhase { RUNNING, PAUSED, GAME_OVER }

    // ---- Immutable value types -------------------------------------------
    public record Vec2(double x, double y) {
        public Vec2 add(Vec2 o) { return new Vec2(x + o.x, y + o.y); }
        public Vec2 sub(Vec2 o) { return new Vec2(x - o.x, y - o.y); }
        public Vec2 scale(double s) { return new Vec2(x * s, y * s); }
        public double len() { return Math.hypot(x, y); }
        public double lenSq() { return x * x + y * y; }
        public Vec2 norm() {
            double l = len();
            return l > 1e-9 ? new Vec2(x / l, y / l) : new Vec2(0, 0);
        }
    }

    public record Entity(EntityKind kind, Vec2 pos, Vec2 vel, double radius) {}

    public record Shard(Vec2 pos, double radius, double spin) {}

    public record Particle(Vec2 pos, Vec2 vel, double life, double maxLife, double size, int colorRgb) {}

    public record InputState(Set<Integer> heldKeys, boolean dashPressed, boolean pausePressed, boolean restartPressed) {}

    public record RenderSnapshot(
            long tick,
            GamePhase phase,
            Vec2 playerPos,
            double playerRadius,
            double playerFacing,
            boolean playerInvulnerable,
            double dashCooldownFrac,
            double dashActiveFrac,
            List<Entity> entities,
            List<Shard> shards,
            List<Particle> particles,
            int score,
            int wave,
            int combo,
            double comboFrac,
            int droppedTicks,
            long seed
    ) {}

    // ---- Mutable simulation state (single-writer) -------------------------
    private final long seed;
    private long rngState;

    private Vec2 playerPos = new Vec2(ARENA_W * 0.5, ARENA_H * 0.5);
    private Vec2 playerVel = new Vec2(0, 0);
    private double playerFacing = 0.0;

    private double dashTimer = 0.0;       // remaining active dash time
    private double dashInvulnTimer = 0.0; // remaining invulnerability
    private double dashCooldownTimer = 0.0;

    private final List<Entity> entities = new ArrayList<>();
    private final List<Shard> shards = new ArrayList<>();
    private final List<Particle> particles = new ArrayList<>();

    private int score = 0;
    private int wave = 1;
    private int combo = 0;
    private double comboTimer = 0.0;

    private GamePhase phase = GamePhase.RUNNING;
    private long tick = 0;

    // Fixed-timestep accumulator
    private double accumulator = 0.0;
    private int droppedTicks = 0;

    // Edge-triggered latches (immune to OS key-repeat)
    private boolean dashLatch = false;
    private boolean pauseLatch = false;
    private boolean restartLatch = false;

    // Wave spawning
    private double waveSpawnTimer = 0.0;
    private int waveSpawnRemaining = 0;

    public GameEngine(long seed) {
        this.seed = seed;
        this.rngState = seed == 0 ? 0x9E3779B97F4A7C15L : seed;
        resetSimulation();
    }

    // ---- Deterministic RNG (xorshift64*) ----------------------------------
    private long nextLong() {
        long x = rngState;
        x ^= x >>> 12;
        x ^= x << 25;
        x ^= x >>> 27;
        rngState = x;
        return x * 0x2545F4914F6CDD1DL;
    }

    private double nextDouble() {
        return (nextLong() >>> 11) * 0x1.0p-53;
    }

    private double nextRange(double lo, double hi) {
        return lo + (hi - lo) * nextDouble();
    }

    // ---- Lifecycle --------------------------------------------------------
    public void resetSimulation() {
        playerPos = new Vec2(ARENA_W * 0.5, ARENA_H * 0.5);
        playerVel = new Vec2(0, 0);
        playerFacing = 0.0;
        dashTimer = 0.0;
        dashInvulnTimer = 0.0;
        dashCooldownTimer = 0.0;
        entities.clear();
        shards.clear();
        particles.clear();
        score = 0;
        wave = 1;
        combo = 0;
        comboTimer = 0.0;
        phase = GamePhase.RUNNING;
        tick = 0;
        accumulator = 0.0;
        droppedTicks = 0;
        dashLatch = false;
        pauseLatch = false;
        restartLatch = false;
        waveSpawnTimer = 0.0;
        waveSpawnRemaining = 0;
        beginWave(1);
    }

    // ---- Input edge latches ----------------------------------------------
    public void onKeyPressed(int keyCode) {
        // Edge-triggered latches; OS key-repeat is filtered by the frame layer
        // (it only calls this on the first press). We still guard with latches.
        if (keyCode == java.awt.event.KeyEvent.VK_SPACE) {
            dashLatch = true;
        } else if (keyCode == java.awt.event.KeyEvent.VK_P) {
            pauseLatch = true;
        } else if (keyCode == java.awt.event.KeyEvent.VK_R) {
            restartLatch = true;
        }
    }

    // ---- Fixed-timestep advance ------------------------------------------
    /**
     * Advance the simulation by a real-time delta (seconds). Clamps delta,
     * runs up to MAX_CATCHUP_STEPS fixed steps, and resets the accumulator on
     * spiral-of-death to avoid unbounded catch-up.
     */
    public void advance(double realDeltaSeconds, InputState input) {
        double delta = Math.min(realDeltaSeconds, MAX_FRAME_DELTA);
        if (delta < 0.0) delta = 0.0;

        // Handle one-shot latches before stepping.
        if (input.restartPressed() || restartLatch) {
            restartLatch = false;
            resetSimulation();
            return;
        }
        if (input.pausePressed() || pauseLatch) {
            pauseLatch = false;
            if (phase == GamePhase.RUNNING) {
                phase = GamePhase.PAUSED;
            } else if (phase == GamePhase.PAUSED) {
                phase = GamePhase.RUNNING;
            }
        }
        if (input.dashPressed() || dashLatch) {
            dashLatch = false;
            tryStartDash();
        }

        if (phase != GamePhase.RUNNING) {
            // Paused or game over: do not accumulate simulation time.
            accumulator = 0.0;
            return;
        }

        accumulator += delta;
        int steps = 0;
        while (accumulator >= FIXED_DT && steps < MAX_CATCHUP_STEPS) {
            step(FIXED_DT, input.heldKeys());
            accumulator -= FIXED_DT;
            steps++;
        }
        if (accumulator >= FIXED_DT) {
            // Spiral-of-death guard: drop remaining backlog.
            int dropped = (int) Math.floor(accumulator / FIXED_DT);
            droppedTicks += dropped;
            accumulator = 0.0;
        }
    }

    // ---- Dash -------------------------------------------------------------
    private void tryStartDash() {
        if (phase != GamePhase.RUNNING) return;
        if (dashCooldownTimer > 0.0) return;
        if (dashTimer > 0.0) return;

        Vec2 dir = playerVel.lenSq() > 1e-6 ? playerVel.norm() : new Vec2(Math.cos(playerFacing), Math.sin(playerFacing));
        playerVel = dir.scale(DASH_SPEED);
        dashTimer = DASH_DURATION;
        dashInvulnTimer = DASH_INVULN;
        dashCooldownTimer = DASH_COOLDOWN;
        emitBurst(playerPos, 18, 0x39FF88, 220.0, 0.35);
    }

    // ---- Core fixed step --------------------------------------------------
    private void step(double dt, Set<Integer> heldKeys) {
        tick++;

        // Timers
        if (dashTimer > 0.0) dashTimer = Math.max(0.0, dashTimer - dt);
        if (dashInvulnTimer > 0.0) dashInvulnTimer = Math.max(0.0, dashInvulnTimer - dt);
        if (dashCooldownTimer > 0.0) dashCooldownTimer = Math.max(0.0, dashCooldownTimer - dt);

        // Combo decay
        if (combo > 0) {
            comboTimer -= dt;
            if (comboTimer <= 0.0) {
                combo--;
                comboTimer = COMBO_DECAY;
            }
        }

        // Player movement
        updatePlayer(dt, heldKeys);

        // Wave spawning
        updateWaveSpawning(dt);

        // Entities
        updateEntities(dt);

        // Shards
        updateShards(dt);

        // Particles
        updateParticles(dt);

        // Collisions (swept-circle)
        resolveCollisions(dt);

        // Wave progression
        checkWaveProgression();
    }

    private void updatePlayer(double dt, Set<Integer> heldKeys) {
        double ax = 0.0, ay = 0.0;
        if (heldKeys.contains(java.awt.event.KeyEvent.VK_LEFT) || heldKeys.contains(java.awt.event.KeyEvent.VK_A)) ax -= 1.0;
        if (heldKeys.contains(java.awt.event.KeyEvent.VK_RIGHT) || heldKeys.contains(java.awt.event.KeyEvent.VK_D)) ax += 1.0;
        if (heldKeys.contains(java.awt.event.KeyEvent.VK_UP) || heldKeys.contains(java.awt.event.KeyEvent.VK_W)) ay -= 1.0;
        if (heldKeys.contains(java.awt.event.KeyEvent.VK_DOWN) || heldKeys.contains(java.awt.event.KeyEvent.VK_S)) ay += 1.0;

        if (dashTimer > 0.0) {
            // During dash, velocity is locked to dash direction; apply light drag.
            playerVel = playerVel.scale(0.94);
        } else {
            Vec2 accel = new Vec2(ax, ay);
            if (accel.lenSq() > 1e-9) {
                accel = accel.norm().scale(PLAYER_ACCEL);
                playerVel = playerVel.add(accel.scale(dt));
                playerFacing = Math.atan2(accel.y(), accel.x());
            }
            // Friction
            playerVel = playerVel.scale(Math.pow(PLAYER_FRICTION, dt * 60.0));
            double sp = playerVel.len();
            if (sp > PLAYER_MAX_SPEED) {
                playerVel = playerVel.scale(PLAYER_MAX_SPEED / sp);
            }
        }

        playerPos = playerPos.add(playerVel.scale(dt));

        // Arena bounds (clamp with bounce damping)
        double minX = PLAYER_RADIUS, maxX = ARENA_W - PLAYER_RADIUS;
        double minY = PLAYER_RADIUS, maxY = ARENA_H - PLAYER_RADIUS;
        if (playerPos.x() < minX) { playerPos = new Vec2(minX, playerPos.y()); playerVel = new Vec2(-playerVel.x() * 0.4, playerVel.y()); }
        if (playerPos.x() > maxX) { playerPos = new Vec2(maxX, playerPos.y()); playerVel = new Vec2(-playerVel.x() * 0.4, playerVel.y()); }
        if (playerPos.y() < minY) { playerPos = new Vec2(playerPos.x(), minY); playerVel = new Vec2(playerVel.x(), -playerVel.y() * 0.4); }
        if (playerPos.y() > maxY) { playerPos = new Vec2(playerPos.x(), maxY); playerVel = new Vec2(playerVel.x(), -playerVel.y() * 0.4); }
    }

    // ---- Wave spawning ----------------------------------------------------
    private void beginWave(int w) {
        wave = w;
        waveSpawnRemaining = 3 + w * 2;
        waveSpawnTimer = 0.0;
        // Seed a few shards at wave start.
        int shardCount = 2 + Math.min(6, w);
        for (int i = 0; i < shardCount; i++) {
            spawnShard();
        }
    }

    private void updateWaveSpawning(double dt) {
        if (waveSpawnRemaining <= 0) return;
        waveSpawnTimer -= dt;
        if (waveSpawnTimer <= 0.0) {
            waveSpawnTimer = Math.max(0.18, 0.9 - wave * 0.05);
            spawnEntityForWave();
            waveSpawnRemaining--;
        }
    }

    private void spawnEntityForWave() {
        // Escalation: more orbs at higher waves.
        boolean orb = wave >= 2 && nextDouble() < Math.min(0.55, 0.18 + wave * 0.04);
        Vec2 pos = randomEdgePosition();
        if (orb) {
            double ang = nextRange(0.0, Math.PI * 2.0);
            double sp = ORB_BASE_SPEED + wave * 8.0;
            Vec2 vel = new Vec2(Math.cos(ang), Math.sin(ang)).scale(sp);
            entities.add(new Entity(EntityKind.ORB, pos, vel, ORB_RADIUS));
        } else {
            double sp = CHASER_BASE_SPEED + wave * 6.0;
            Vec2 dir = playerPos.sub(pos).norm();
            entities.add(new Entity(EntityKind.CHASER, pos, dir.scale(sp), CHASER_RADIUS));
        }
    }

    private Vec2 randomEdgePosition() {
        double side = nextDouble();
        double margin = 24.0;
        if (side < 0.25) return new Vec2(nextRange(margin, ARENA_W - margin), margin);
        if (side < 0.5) return new Vec2(nextRange(margin, ARENA_W - margin), ARENA_H - margin);
        if (side < 0.75) return new Vec2(margin, nextRange(margin, ARENA_H - margin));
        return new Vec2(ARENA_W - margin, nextRange(margin, ARENA_H - margin));
    }

    private void spawnShard() {
        double margin = 40.0;
        Vec2 pos = new Vec2(nextRange(margin, ARENA_W - margin), nextRange(margin, ARENA_H - margin));
        shards.add(new Shard(pos, SHARD_RADIUS, nextRange(0.0, Math.PI * 2.0)));
    }

    // ---- Entity update ----------------------------------------------------
    private void updateEntities(double dt) {
        Iterator<Entity> it = entities.iterator();
        while (it.hasNext()) {
            Entity e = it.next();
            Vec2 pos = e.pos();
            Vec2 vel = e.vel();

            if (e.kind() == EntityKind.CHASER) {
                Vec2 toPlayer = playerPos.sub(pos);
                double dist = toPlayer.len();
                if (dist > 1e-6) {
                    Vec2 desired = toPlayer.norm().scale(vel.len());
                    // Steer toward player with limited turn rate.
                    Vec2 steer = desired.sub(vel).scale(Math.min(1.0, dt * 3.5));
                    vel = vel.add(steer);
                }
            } else {
                // ORB: ricochet off arena bounds.
                double minX = e.radius(), maxX = ARENA_W - e.radius();
                double minY = e.radius(), maxY = ARENA_H - e.radius();
                if (pos.x() < minX) { pos = new Vec2(minX, pos.y()); vel = new Vec2(-vel.x(), vel.y()); }
                if (pos.x() > maxX) { pos = new Vec2(maxX, pos.y()); vel = new Vec2(-vel.x(), vel.y()); }
                if (pos.y() < minY) { pos = new Vec2(pos.x(), minY); vel = new Vec2(vel.x(), -vel.y()); }
                if (pos.y() > maxY) { pos = new Vec2(pos.x(), maxY); vel = new Vec2(vel.x(), -vel.y()); }
            }

            pos = pos.add(vel.scale(dt));
            it.remove();
            entities.add(new Entity(e.kind(), pos, vel, e.radius()));
        }
    }

    // ---- Shard update -----------------------------------------------------
    private void updateShards(double dt) {
        Iterator<Shard> it = shards.iterator();
        while (it.hasNext()) {
            Shard s = it.next();
            double spin = s.spin() + dt * 2.0;
            it.remove();
            shards.add(new Shard(s.pos(), s.radius(), spin));
        }
    }

    // ---- Particle update --------------------------------------------------
    private void updateParticles(double dt) {
        Iterator<Particle> it = particles.iterator();
        while (it.hasNext()) {
            Particle p = it.next();
            double life = p.life() - dt;
            if (life <= 0.0) {
                it.remove();
                continue;
            }
            Vec2 pos = p.pos().add(p.vel().scale(dt));
            Vec2 vel = p.vel().scale(0.94);
            it.remove();
            particles.add(new Particle(pos, vel, life, p.maxLife(), p.size(), p.colorRgb()));
        }
        // Cap particle count.
        while (particles.size() > MAX_PARTICLES) {
            particles.remove(0);
        }
    }

    // ---- Swept-circle collision ------------------------------------------
    private void resolveCollisions(double dt) {
        // Compute sub-steps from max displacement / min radius, capped at 8.
        double maxDisp = playerVel.len() * dt;
        double minRadius = PLAYER_RADIUS;
        for (Entity e : entities) {
            double d = e.vel().len() * dt;
            if (d > maxDisp) maxDisp = d;
            if (e.radius() < minRadius) minRadius = e.radius();
        }
        int subSteps = (int) Math.ceil(maxDisp / Math.max(1e-6, minRadius));
        if (subSteps < 1) subSteps = 1;
        if (subSteps > 8) subSteps = 8;

        double subDt = dt / subSteps;
        for (int s = 0; s < subSteps; s++) {
            // Player vs entities
            for (Entity e : entities) {
                double rr = PLAYER_RADIUS + e.radius();
                if (playerPos.sub(e.pos()).lenSq() <= rr * rr) {
                    if (dashInvulnTimer > 0.0) {
                        // Dash invulnerability: destroy entity, award score.
                        entities.remove(e);
                        score += 25 * Math.max(1, combo);
                        emitBurst(e.pos(), 14, 0x39FF88, 180.0, 0.4);
                        break;
                    } else {
                        phase = GamePhase.GAME_OVER;
                        emitBurst(playerPos, 40, 0xFF3B6B, 260.0, 0.6);
                        return;
                    }
                }
            }
            // Player vs shards
            Iterator<Shard> sit = shards.iterator();
            while (sit.hasNext()) {
                Shard sh = sit.next();
                double rr = PLAYER_RADIUS + sh.radius();
                if (playerPos.sub(sh.pos()).lenSq() <= rr * rr) {
                    sit.remove();
                    combo = Math.min(COMBO_MAX, combo + 1);
                    comboTimer = COMBO_DECAY;
                    score += 10 * combo;
                    emitBurst(sh.pos(), 12, 0x39FF88, 160.0, 0.35);
                }
            }
            // Advance positions by subDt for swept accuracy.
            if (s < subSteps - 1) {
                playerPos = playerPos.add(playerVel.scale(subDt));
                for (int i = 0; i < entities.size(); i++) {
                    Entity e = entities.get(i);
                    entities.set(i, new Entity(e.kind(), e.pos().add(e.vel().scale(subDt)), e.vel(), e.radius()));
                }
            }
        }
    }

    // ---- Wave progression -------------------------------------------------
    private void checkWaveProgression() {
        if (waveSpawnRemaining <= 0 && entities.isEmpty()) {
            beginWave(wave + 1);
        }
    }

    // ---- Particle burst emission -----------------------------------------
    private void emitBurst(Vec2 origin, int count, int colorRgb, double speed, double life) {
        for (int i = 0; i < count; i++) {
            double ang = nextRange(0.0, Math.PI * 2.0);
            double sp = speed * nextRange(0.3, 1.0);
            Vec2 vel = new Vec2(Math.cos(ang), Math.sin(ang)).scale(sp);
            double l = life * nextRange(0.6, 1.0);
            particles.add(new Particle(origin, vel, l, l, nextRange(1.5, 3.5), colorRgb));
        }
    }

    // ---- Snapshot publication --------------------------------------------
    public RenderSnapshot snapshot() {
        double dashCooldownFrac = dashCooldownTimer <= 0.0 ? 1.0 : 1.0 - (dashCooldownTimer / DASH_COOLDOWN);
        double dashActiveFrac = dashTimer <= 0.0 ? 0.0 : dashTimer / DASH_DURATION;
        double comboFrac = combo <= 0 ? 0.0 : Math.max(0.0, comboTimer / COMBO_DECAY);

        return new RenderSnapshot(
                tick,
                phase,
                playerPos,
                PLAYER_RADIUS,
                playerFacing,
                dashInvulnTimer > 0.0,
                dashCooldownFrac,
                dashActiveFrac,
                Collections.unmodifiableList(new ArrayList<>(entities)),
                Collections.unmodifiableList(new ArrayList<>(shards)),
                Collections.unmodifiableList(new ArrayList<>(particles)),
                score,
                wave,
                combo,
                comboFrac,
                droppedTicks,
                seed
        );
    }

    // ---- Accessors for frame layer ---------------------------------------
    public GamePhase phase() { return phase; }
    public int droppedTicks() { return droppedTicks; }
    public long tick() { return tick; }
}
// === [MESH-SEAM: SECTION 2 END] ===