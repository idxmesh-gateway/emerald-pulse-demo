// === [MESH-SEAM: SECTION 1 START — ENGINE CORE: FIXED TIMESTEP, INPUT STATE, RENDER SNAPSHOT RECORDS] ===
// PSEUDO-BLUEPRINT:
//   1. Immutable records: Vec2, EntitySnapshot, ParticleSnapshot, RenderSnapshot (all final, defensive copies).
//   2. Constants: FIXED_DT=1/60, MAX_CATCH_UP_STEPS=5, MAX_DELTA_MS=250, MIN_RADIUS, MAX_SUBSTEPS=8.
//   3. Input state: EnumSet<Key> held (Heap-held, immune to OS repeat), edge-triggered latches
//      (dashLatch, pauseLatch, restartLatch) consumed exactly once per advance().
//   4. Single-writer simulation: advance(long nowNanos) clamps delta, accumulates, steps fixed dt,
//      resets accumulator + increments droppedTicks on spiral-of-death.
//   5. Public API: setHeld, pressDash, pressPause, pressRestart, advance, snapshot, reset.
//   6. Internal mutable entity lists (chaser, orb, shard, particle) + combo/wave/score state.
//   7. Swept-circle collision helper with substeps = clamp(ceil(maxDisp/minRadius),1,8).
//   8. Wave escalation + particle burst event emission (deferred to Section 2 for full sim logic;
//      Section 1 provides the scaffolding, records, and stepping skeleton with hooks).

package com.idxmesh.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Emerald Pulse — deterministic single-writer fixed-timestep simulation core.
 * Section 1: fixed timestep, input state, immutable RenderSnapshot records, public API.
 */
public final class GameEngine {

    // ---- Fixed-timestep constants ----
    public static final double FIXED_DT = 1.0 / 60.0;          // seconds per simulation step
    public static final int MAX_CATCH_UP_STEPS = 5;            // max steps per advance()
    public static final long MAX_DELTA_MS = 250L;              // clamp wall-clock delta
    public static final int MAX_SUBSTEPS = 8;                  // swept-collision substep cap

    // ---- World bounds (logical units; renderer scales) ----
    public static final double WORLD_W = 960.0;
    public static final double WORLD_H = 640.0;

    // ---- Input keys (held state) ----
    public enum Key { UP, DOWN, LEFT, RIGHT }

    // ---- Immutable value record: 2D vector ----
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
        public static Vec2 of(double x, double y) { return new Vec2(x, y); }
        public static final Vec2 ZERO = new Vec2(0, 0);
    }

    // ---- Immutable entity snapshot (render-facing) ----
    public record EntitySnapshot(
            int id,
            Kind kind,
            double x,
            double y,
            double radius,
            double vx,
            double vy,
            double angle,
            double health,
            boolean invulnerable
    ) {
        public enum Kind { PLAYER, CHASER, ORB, SHARD }
    }

    // ---- Immutable particle snapshot (render-facing) ----
    public record ParticleSnapshot(
            double x,
            double y,
            double vx,
            double vy,
            double radius,
            double life,      // remaining life seconds
            double maxLife,   // original life seconds
            int colorRgb
    ) {}

    // ---- Immutable render snapshot published each advance() ----
    public record RenderSnapshot(
            long tick,
            double simTime,
            int score,
            int wave,
            double comboMultiplier,
            double dashCooldownRemaining,
            double dashCooldownTotal,
            boolean dashReady,
            boolean paused,
            boolean gameOver,
            double playerX,
            double playerY,
            double playerRadius,
            boolean playerInvulnerable,
            List<EntitySnapshot> entities,
            List<ParticleSnapshot> particles,
            long droppedTicks
    ) {
        public RenderSnapshot {
            entities = List.copyOf(entities);
            particles = List.copyOf(particles);
        }
    }

    // ---- Internal mutable entity (single-writer, never escapes) ----
    private static final class MutableEntity {
        int id;
        EntitySnapshot.Kind kind;
        double x, y;
        double vx, vy;
        double radius;
        double angle;
        double health;
        boolean invulnerable;
        double invulnTimer;
        // orb-specific
        double orbSpeed;
        // shard-specific
        double shardValue;
        double shardSpin;
        // chaser-specific
        double chaserSpeed;
    }

    // ---- Internal mutable particle ----
    private static final class MutableParticle {
        double x, y, vx, vy, radius, life, maxLife;
        int colorRgb;
    }

    // ---- Simulation state (single-writer) ----
    private final List<MutableEntity> entities = new ArrayList<>();
    private final List<MutableParticle> particles = new ArrayList<>();
    private final Set<Key> held = EnumSet.noneOf(Key.class);

    // Edge-triggered latches (consumed once per advance)
    private boolean dashLatch = false;
    private boolean pauseLatch = false;
    private boolean restartLatch = false;

    private long tick = 0L;
    private double simTime = 0.0;
    private double accumulator = 0.0;
    private long lastAdvanceNanos = -1L;
    private long droppedTicks = 0L;

    private int score = 0;
    private int wave = 1;
    private double comboMultiplier = 1.0;
    private double comboDecayTimer = 0.0;

    private boolean paused = false;
    private boolean gameOver = false;

    // Player state
    private double playerX = WORLD_W * 0.5;
    private double playerY = WORLD_H * 0.5;
    private double playerVx = 0.0;
    private double playerVy = 0.0;
    private double playerRadius = 12.0;
    private boolean playerInvulnerable = false;
    private double playerInvulnTimer = 0.0;

    // Dash state
    private double dashCooldownRemaining = 0.0;
    private double dashCooldownTotal = 1.2;
    private double dashInvulnDuration = 0.25;
    private double dashSpeed = 720.0;
    private double dashDuration = 0.14;
    private double dashTimer = 0.0;
    private double dashDirX = 0.0;
    private double dashDirY = 0.0;

    // Wave spawn bookkeeping
    private double waveSpawnTimer = 0.0;
    private int nextEntityId = 1;

    // Player movement tuning
    private static final double PLAYER_ACCEL = 2600.0;
    private static final double PLAYER_MAX_SPEED = 300.0;
    private static final double PLAYER_FRICTION = 8.0;

    // ---- Public API ----

    /** Set held-key state (immune to OS key-repeat; idempotent). */
    public void setHeld(Key key, boolean down) {
        if (key == null) return;
        if (down) held.add(key); else held.remove(key);
    }

    /** Edge-triggered dash request (Space). Consumed on next advance(). */
    public void pressDash() { dashLatch = true; }

    /** Edge-triggered pause toggle (P). Consumed on next advance(). */
    public void pressPause() { pauseLatch = true; }

    /** Edge-triggered instant restart (R). Consumed on next advance(). */
    public void pressRestart() { restartLatch = true; }

    /** Reset entire simulation to initial state. */
    public void reset() {
        entities.clear();
        particles.clear();
        held.clear();
        dashLatch = false;
        pauseLatch = false;
        restartLatch = false;
        tick = 0L;
        simTime = 0.0;
        accumulator = 0.0;
        lastAdvanceNanos = -1L;
        droppedTicks = 0L;
        score = 0;
        wave = 1;
        comboMultiplier = 1.0;
        comboDecayTimer = 0.0;
        paused = false;
        gameOver = false;
        playerX = WORLD_W * 0.5;
        playerY = WORLD_H * 0.5;
        playerVx = 0.0;
        playerVy = 0.0;
        playerRadius = 12.0;
        playerInvulnerable = false;
        playerInvulnTimer = 0.0;
        dashCooldownRemaining = 0.0;
        dashTimer = 0.0;
        dashDirX = 0.0;
        dashDirY = 0.0;
        waveSpawnTimer = 0.0;
        nextEntityId = 1;
        seedInitialWave();
    }

    /**
     * Advance simulation using wall-clock nanoseconds.
     * Clamps delta to MAX_DELTA_MS, accumulates, steps fixed FIXED_DT up to
     * MAX_CATCH_UP_STEPS; on spiral-of-death resets accumulator and counts dropped ticks.
     */
    public void advance(long nowNanos) {
        if (lastAdvanceNanos < 0L) {
            lastAdvanceNanos = nowNanos;
            return;
        }
        long deltaNanos = nowNanos - lastAdvanceNanos;
        lastAdvanceNanos = nowNanos;
        if (deltaNanos < 0L) deltaNanos = 0L;

        long deltaMs = deltaNanos / 1_000_000L;
        if (deltaMs > MAX_DELTA_MS) deltaMs = MAX_DELTA_MS;
        double deltaSec = deltaMs / 1000.0;

        // Consume edge latches once per advance (before stepping)
        if (restartLatch) {
            restartLatch = false;
            reset();
            return;
        }
        if (pauseLatch) {
            pauseLatch = false;
            if (!gameOver) paused = !paused;
        }
        boolean dashRequested = dashLatch;
        dashLatch = false;

        if (paused || gameOver) {
            // Still consume dash latch so it doesn't queue while paused
            return;
        }

        accumulator += deltaSec;

        int steps = 0;
        while (accumulator >= FIXED_DT && steps < MAX_CATCH_UP_STEPS) {
            stepFixed(FIXED_DT, dashRequested && steps == 0);
            accumulator -= FIXED_DT;
            steps++;
        }

        // Spiral-of-death guard: if accumulator still exceeds one step after cap,
        // drop remaining time and count dropped ticks.
        if (accumulator >= FIXED_DT) {
            long dropped = (long) Math.floor(accumulator / FIXED_DT);
            droppedTicks += dropped;
            accumulator = 0.0;
        }
    }

    /** Publish an immutable snapshot of current state for the renderer. */
    public RenderSnapshot snapshot() {
        List<EntitySnapshot> es = new ArrayList<>(entities.size() + 1);
        // Player as entity 0
        es.add(new EntitySnapshot(
                0,
                EntitySnapshot.Kind.PLAYER,
                playerX, playerY,
                playerRadius,
                playerVx, playerVy,
                0.0,
                1.0,
                playerInvulnerable
        ));
        for (MutableEntity e : entities) {
            es.add(new EntitySnapshot(
                    e.id, e.kind, e.x, e.y, e.radius,
                    e.vx, e.vy, e.angle, e.health, e.invulnerable
            ));
        }
        List<ParticleSnapshot> ps = new ArrayList<>(particles.size());
        for (MutableParticle p : particles) {
            ps.add(new ParticleSnapshot(
                    p.x, p.y, p.vx, p.vy, p.radius, p.life, p.maxLife, p.colorRgb
            ));
        }
        return new RenderSnapshot(
                tick, simTime, score, wave, comboMultiplier,
                dashCooldownRemaining, dashCooldownTotal,
                dashCooldownRemaining <= 0.0,
                paused, gameOver,
                playerX, playerY, playerRadius, playerInvulnerable,
                es, ps, droppedTicks
        );
    }

    // ---- Fixed-step simulation (single-writer) ----

    private void stepFixed(double dt, boolean dashRequested) {
        tick++;
        simTime += dt;

        // 1. Player input -> acceleration
        double ax = 0.0, ay = 0.0;
        if (held.contains(Key.LEFT))  ax -= 1.0;
        if (held.contains(Key.RIGHT)) ax += 1.0;
        if (held.contains(Key.UP))    ay -= 1.0;
        if (held.contains(Key.DOWN))  ay += 1.0;
        double alen = Math.hypot(ax, ay);
        if (alen > 1e-9) { ax /= alen; ay /= alen; }

        // 2. Dash trigger
        if (dashRequested && dashCooldownRemaining <= 0.0 && dashTimer <= 0.0) {
            double dx = ax, dy = ay;
            if (Math.hypot(dx, dy) < 1e-9) {
                // Default dash direction: current velocity or facing right
                double vlen = Math.hypot(playerVx, playerVy);
                if (vlen > 1e-9) { dx = playerVx / vlen; dy = playerVy / vlen; }
                else { dx = 1.0; dy = 0.0; }
            }
            dashDirX = dx;
            dashDirY = dy;
            dashTimer = dashDuration;
            dashCooldownRemaining = dashCooldownTotal;
            playerInvulnerable = true;
            playerInvulnTimer = Math.max(playerInvulnTimer, dashInvulnDuration);
            emitBurst(playerX, playerY, 14, 0x39FF88, 180.0, 0.35);
        }

        // 3. Player integration
        if (dashTimer > 0.0) {
            dashTimer -= dt;
            playerVx = dashDirX * dashSpeed;
            playerVy = dashDirY * dashSpeed;
            // Trail particles during dash
            if (tick % 2 == 0) {
                emitBurst(playerX, playerY, 2, 0x39FF88, 60.0, 0.22);
            }
        } else {
            playerVx += ax * PLAYER_ACCEL * dt;
            playerVy += ay * PLAYER_ACCEL * dt;
            // Friction
            double fr = Math.max(0.0, 1.0 - PLAYER_FRICTION * dt);
            playerVx *= fr;
            playerVy *= fr;
            // Clamp speed
            double sp = Math.hypot(playerVx, playerVy);
            if (sp > PLAYER_MAX_SPEED) {
                double k = PLAYER_MAX_SPEED / sp;
                playerVx *= k;
                playerVy *= k;
            }
        }
        playerX += playerVx * dt;
        playerY += playerVy * dt;

        // Clamp to world bounds
        playerX = clamp(playerX, playerRadius, WORLD_W - playerRadius);
        playerY = clamp(playerY, playerRadius, WORLD_H - playerRadius);

        // 4. Timers
        if (dashCooldownRemaining > 0.0) dashCooldownRemaining = Math.max(0.0, dashCooldownRemaining - dt);
        if (playerInvulnTimer > 0.0) {
            playerInvulnTimer -= dt;
            if (playerInvulnTimer <= 0.0) playerInvulnerable = false;
        }
        if (comboDecayTimer > 0.0) {
            comboDecayTimer -= dt;
            if (comboDecayTimer <= 0.0) {
                comboMultiplier = 1.0;
            }
        }

        // 5. Wave spawning
        waveSpawnTimer -= dt;
        if (waveSpawnTimer <= 0.0) {
            spawnWaveEntities();
            waveSpawnTimer = Math.max(1.2, 3.0 - wave * 0.15);
        }

        // 6. Entity updates + swept collision
        updateEntities(dt);

        // 7. Particle updates
        updateParticles(dt);

        // 8. Wave progression
        if (entities.isEmpty() && waveSpawnTimer < 0.5) {
            wave++;
            waveSpawnTimer = 1.0;
        }
    }

    // ---- Entity update + swept-circle collision ----

    private void updateEntities(double dt) {
        // Compute max displacement for substep derivation
        double maxDisp = Math.hypot(playerVx, playerVy) * dt;
        double minRadius = playerRadius;
        for (MutableEntity e : entities) {
            double d = Math.hypot(e.vx, e.vy) * dt;
            if (d > maxDisp) maxDisp = d;
            if (e.radius < minRadius) minRadius = e.radius;
        }
        int substeps = (int) Math.ceil(maxDisp / Math.max(1e-6, minRadius));
        if (substeps < 1) substeps = 1;
        if (substeps > MAX_SUBSTEPS) substeps = MAX_SUBSTEPS;
        double subDt = dt / substeps;

        for (int s = 0; s < substeps; s++) {
            // Move entities
            for (int i = entities.size() - 1; i >= 0; i--) {
                MutableEntity e = entities.get(i);
                e.x += e.vx * subDt;
                e.y += e.vy * subDt;
                e.angle += subDt * 2.0;

                // Orb bounce off walls
                if (e.kind == EntitySnapshot.Kind.ORB) {
                    if (e.x - e.radius < 0.0) { e.x = e.radius; e.vx = Math.abs(e.vx); }
                    if (e.x + e.radius > WORLD_W) { e.x = WORLD_W - e.radius; e.vx = -Math.abs(e.vx); }
                    if (e.y - e.radius < 0.0) { e.y = e.radius; e.vy = Math.abs(e.vy); }
                    if (e.y + e.radius > WORLD_H) { e.y = WORLD_H - e.radius; e.vy = -Math.abs(e.vy); }
                }

                // Chaser steering toward player
                if (e.kind == EntitySnapshot.Kind.CHASER) {
                    double dx = playerX - e.x;
                    double dy = playerY - e.y;
                    double dl = Math.hypot(dx, dy);
                    if (dl > 1e-6) {
                        double sp = e.chaserSpeed;
                        e.vx = (dx / dl) * sp;
                        e.vy = (dy / dl) * sp;
                    }
                }

                // Shard spin
                if (e.kind == EntitySnapshot.Kind.SHARD) {
                    e.shardSpin += subDt * 3.0;
                }

                // Collision with player
                double dx = e.x - playerX;
                double dy = e.y - playerY;
                double dist = Math.hypot(dx, dy);
                double minDist = e.radius + playerRadius;
                if (dist < minDist) {
                    if (e.kind == EntitySnapshot.Kind.SHARD) {
                        // Pickup
                        score += (int) Math.round(e.shardValue * comboMultiplier);
                        comboMultiplier = Math.min(8.0, comboMultiplier + 0.25);
                        comboDecayTimer = 2.5;
                        emitBurst(e.x, e.y, 10, 0x39FF88, 140.0, 0.4);
                        entities.remove(i);
                        continue;
                    } else if (!playerInvulnerable) {
                        // Hit
                        gameOver = true;
                        emitBurst(playerX, playerY, 40, 0xFF3366, 260.0, 0.7);
                        return;
                    }
                }
            }
        }
    }

    // ---- Particle updates ----

    private void updateParticles(double dt) {
        for (int i = particles.size() - 1; i >= 0; i--) {
            MutableParticle p = particles.get(i);
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.vx *= Math.max(0.0, 1.0 - 3.0 * dt);
            p.vy *= Math.max(0.0, 1.0 - 3.0 * dt);
            p.life -= dt;
            if (p.life <= 0.0) particles.remove(i);
        }
    }

    // ---- Particle burst emission ----

    private void emitBurst(double x, double y, int count, int colorRgb, double speed, double life) {
        for (int i = 0; i < count; i++) {
            double ang = Math.random() * Math.PI * 2.0;
            double sp = speed * (0.4 + Math.random() * 0.6);
            MutableParticle p = new MutableParticle();
            p.x = x;
            p.y = y;
            p.vx = Math.cos(ang) * sp;
            p.vy = Math.sin(ang) * sp;
            p.radius = 1.5 + Math.random() * 2.0;
            p.life = life * (0.6 + Math.random() * 0.4);
            p.maxLife = p.life;
            p.colorRgb = colorRgb;
            particles.add(p);
        }
    }

    // ---- Wave spawning ----

    private void seedInitialWave() {
        // Spawn a few shards and one chaser to start
        for (int i = 0; i < 3; i++) spawnShard();
        spawnChaser();
        waveSpawnTimer = 2.0;
    }

    private void spawnWaveEntities() {
        int chasers = Math.min(6, 1 + wave / 2);
        int orbs = Math.min(4, wave / 3);
        int shards = 2 + (wave % 3);
        for (int i = 0; i < chasers; i++) spawnChaser();
        for (int i = 0; i < orbs; i++) spawnOrb();
        for (int i = 0; i < shards; i++) spawnShard();
    }

    private void spawnChaser() {
        MutableEntity e = new MutableEntity();
        e.id = nextEntityId++;
        e.kind = EntitySnapshot.Kind.CHASER;
        double[] pos = randomEdgePosition(18.0);
        e.x = pos[0];
        e.y = pos[1];
        e.radius = 14.0;
        e.chaserSpeed = 90.0 + wave * 12.0;
        e.vx = 0.0;
        e.vy = 0.0;
        e.health = 1.0;
        entities.add(e);
    }

    private void spawnOrb() {
        MutableEntity e = new MutableEntity();
        e.id = nextEntityId++;
        e.kind = EntitySnapshot.Kind.ORB;
        double[] pos = randomEdgePosition(16.0);
        e.x = pos[0];
        e.y = pos[1];
        e.radius = 12.0;
        double ang = Math.random() * Math.PI * 2.0;
        e.orbSpeed = 160.0 + wave * 15.0;
        e.vx = Math.cos(ang) * e.orbSpeed;
        e.vy = Math.sin(ang) * e.orbSpeed;
        e.health = 1.0;
        entities.add(e);
    }

    private void spawnShard() {
        MutableEntity e = new MutableEntity();
        e.id = nextEntityId++;
        e.kind = EntitySnapshot.Kind.SHARD;
        e.x = 40.0 + Math.random() * (WORLD_W - 80.0);
        e.y = 40.0 + Math.random() * (WORLD_H - 80.0);
        e.radius = 8.0;
        e.vx = 0.0;
        e.vy = 0.0;
        e.shardValue = 10.0;
        e.shardSpin = Math.random() * Math.PI * 2.0;
        e.health = 1.0;
        entities.add(e);
    }

    private double[] randomEdgePosition(double margin) {
        int edge = (int) (Math.random() * 4.0);
        double x, y;
        switch (edge) {
            case 0 -> { x = margin + Math.random() * (WORLD_W - 2 * margin); y = margin; }
            case 1 -> { x = margin + Math.random() * (WORLD_W - 2 * margin); y = WORLD_H - margin; }
            case 2 -> { x = margin; y = margin + Math.random() * (WORLD_H - 2 * margin); }
            default -> { x = WORLD_W - margin; y = margin + Math.random() * (WORLD_H - 2 * margin); }
        }
        return new double[]{x, y};
    }

    // ---- Utility ----

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ---- Accessors for renderer (read-only) ----

    public boolean isPaused() { return paused; }
    public boolean isGameOver() { return gameOver; }
    public long getDroppedTicks() { return droppedTicks; }
    public int getScore() { return score; }
    public int getWave() { return wave; }
    public double getComboMultiplier() { return comboMultiplier; }
    public double getDashCooldownRemaining() { return dashCooldownRemaining; }
    public double getDashCooldownTotal() { return dashCooldownTotal; }
    public double getPlayerX() { return playerX; }
    public double getPlayerY() { return playerY; }
    public double getPlayerRadius() { return playerRadius; }
    public boolean isPlayerInvulnerable() { return playerInvulnerable; }
    public long getTick() { return tick; }
    public double getSimTime() { return simTime; }
}
// === [MESH-SEAM: SECTION 1 END] ===