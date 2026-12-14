// === [MESH-SEAM: SECTION 2 START — NEON RENDERER: VECTOR ENTITIES, PARTICLE TRAILS, HUD AND OVERLAYS] ===
// PSEUDO_BLUEPRINT:
//   - RendererPanel extends JPanel: holds volatile RenderSnapshot, paints via paintComponent(Graphics2D)
//   - Enable antialiasing + stroke caps/joins for crisp neon vector look
//   - Background: deep near-black fill + subtle radial vignette
//   - Draw order: particles (alpha-decayed trails) -> shards -> orbs -> chasers -> player (with dash invuln glow) -> HUD -> overlays
//   - Neon helper: drawGlowStroke(g2, shape, coreColor, glowColor, width) draws wide translucent glow then thin bright core
//   - HUD: top-left Score/Wave, top-right Combo (scales/colors with multiplier), bottom-center Dash meter bar
//   - Overlays: PAUSED (dim + centered text), GAME OVER (dim + score + "Press R to restart")
//   - All colors/geometry derived purely from immutable snapshot; no simulation state touched here
// === [MESH-SEAM: SECTION 2 END] ===

package com.idxmesh.arcade;

import javax.swing.JPanel;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.util.List;

/**
 * Neon vector renderer for Emerald Pulse.
 *
 * <p>This panel is a pure consumer of immutable {@link GameEngine.RenderSnapshot} records. It holds
 * no simulation state and performs no mutation of engine data; every frame is derived solely from
 * the most recently published snapshot. All drawing is done with {@link Graphics2D} vector strokes
 * (no raster assets), giving a crisp neon aesthetic at 60 FPS.
 */
final class RendererPanel extends JPanel {

    private static final long serialVersionUID = 1L;

    // --- Palette (neon on deep space) ---
    private static final Color BG_DEEP = new Color(6, 10, 14);
    private static final Color BG_VIGNETTE = new Color(2, 4, 6);
    private static final Color NEON_EMERALD = new Color(46, 255, 168);
    private static final Color NEON_EMERALD_DIM = new Color(20, 120, 84);
    private static final Color NEON_CYAN = new Color(90, 220, 255);
    private static final Color NEON_MAGENTA = new Color(255, 70, 190);
    private static final Color NEON_AMBER = new Color(255, 196, 64);
    private static final Color NEON_RED = new Color(255, 84, 84);
    private static final Color HUD_TEXT = new Color(210, 240, 230);
    private static final Color HUD_DIM = new Color(120, 150, 140);
    private static final Color OVERLAY_DIM = new Color(0, 0, 0, 170);

    // --- Fonts (cached; monospaced for arcade feel) ---
    private static final Font FONT_HUD = new Font(Font.MONOSPACED, Font.BOLD, 18);
    private static final Font FONT_HUD_SMALL = new Font(Font.MONOSPACED, Font.BOLD, 13);
    private static final Font FONT_COMBO = new Font(Font.MONOSPACED, Font.BOLD, 22);
    private static final Font FONT_TITLE = new Font(Font.MONOSPACED, Font.BOLD, 44);
    private static final Font FONT_SUBTITLE = new Font(Font.MONOSPACED, Font.BOLD, 20);

    /** Latest immutable snapshot published by the engine. Never mutated here. */
    private volatile GameEngine.RenderSnapshot snapshot;

    RendererPanel() {
        setBackground(BG_DEEP);
        setDoubleBuffered(true);
        setOpaque(true);
        setFocusable(true);
    }

    /** Publishes a new immutable snapshot for the next paint. */
    void setSnapshot(final GameEngine.RenderSnapshot snapshot) {
        this.snapshot = snapshot;
    }

    @Override
    protected void paintComponent(final Graphics g) {
        super.paintComponent(g);
        final Graphics2D g2 = (Graphics2D) g.create();
        try {
            configureQuality(g2);
            final int w = getWidth();
            final int h = getHeight();
            drawBackground(g2, w, h);

            final GameEngine.RenderSnapshot snap = this.snapshot;
            if (snap == null) {
                drawCenteredText(g2, "EMERALD PULSE", FONT_TITLE, NEON_EMERALD, w, h / 2 - 20);
                drawCenteredText(g2, "initializing...", FONT_SUBTITLE, HUD_DIM, w, h / 2 + 24);
                return;
            }

            drawParticles(g2, snap.particles());
            drawShards(g2, snap.shards());
            drawOrbs(g2, snap.orbs());
            drawChasers(g2, snap.chasers());
            drawPlayer(g2, snap);

            drawHud(g2, snap, w, h);

            if (snap.paused()) {
                drawPauseOverlay(g2, w, h);
            }
            if (snap.gameOver()) {
                drawGameOverOverlay(g2, snap, w, h);
            }
        } finally {
            g2.dispose();
        }
    }

    // ------------------------------------------------------------------
    // Quality / background
    // ------------------------------------------------------------------

    private static void configureQuality(final Graphics2D g2) {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }

    private static void drawBackground(final Graphics2D g2, final int w, final int h) {
        g2.setColor(BG_DEEP);
        g2.fillRect(0, 0, w, h);

        // Subtle radial vignette: darker toward edges.
        final float cx = w * 0.5f;
        final float cy = h * 0.5f;
        final float radius = Math.max(w, h) * 0.75f;
        final GradientPaint vignette = new GradientPaint(
                cx, cy, new Color(10, 18, 24, 0),
                cx, cy + radius, new Color(BG_VIGNETTE.getRed(), BG_VIGNETTE.getGreen(), BG_VIGNETTE.getBlue(), 200));
        g2.setPaint(vignette);
        g2.fillRect(0, 0, w, h);

        // Faint grid for depth (very low alpha).
        g2.setColor(new Color(30, 60, 50, 26));
        g2.setStroke(new BasicStroke(1f));
        final int step = 48;
        for (int x = 0; x < w; x += step) {
            g2.drawLine(x, 0, x, h);
        }
        for (int y = 0; y < h; y += step) {
            g2.drawLine(0, y, w, y);
        }
    }

    // ------------------------------------------------------------------
    // Neon stroke helper
    // ------------------------------------------------------------------

    /**
     * Draws a neon stroke: a wide translucent glow pass followed by a thin bright core pass.
     */
    private static void neonStroke(final Graphics2D g2, final java.awt.Shape shape,
                                   final Color core, final Color glow, final float coreWidth) {
        final float glowWidth = coreWidth * 3.2f;
        g2.setStroke(new BasicStroke(glowWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.setColor(withAlpha(glow, 70));
        g2.draw(shape);

        g2.setStroke(new BasicStroke(coreWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.setColor(core);
        g2.draw(shape);
    }

    private static Color withAlpha(final Color c, final int alpha) {
        final int a = Math.max(0, Math.min(255, alpha));
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), a);
    }

    // ------------------------------------------------------------------
    // Entities
    // ------------------------------------------------------------------

    private static void drawParticles(final Graphics2D g2, final List<GameEngine.Particle> particles) {
        if (particles == null || particles.isEmpty()) {
            return;
        }
        for (final GameEngine.Particle p : particles) {
            final float life = clamp01(p.life());
            final int alpha = (int) (life * 255f);
            if (alpha <= 2) {
                continue;
            }
            final Color base = particleColor(p.kind());
            final Color c = withAlpha(base, alpha);
            final float r = Math.max(0.6f, p.radius() * (0.4f + 0.6f * life));

            // Trail: short line from previous position to current, fading.
            final double dx = p.x() - p.prevX();
            final double dy = p.y() - p.prevY();
            if (dx * dx + dy * dy > 0.25) {
                final Line2D trail = new Line2D.Double(p.prevX(), p.prevY(), p.x(), p.y());
                g2.setStroke(new BasicStroke(r * 1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.setColor(withAlpha(base, alpha / 2));
                g2.draw(trail);
            }

            // Glow dot.
            final Ellipse2D dot = new Ellipse2D.Double(p.x() - r, p.y() - r, r * 2.0, r * 2.0);
            g2.setColor(withAlpha(base, Math.min(255, alpha + 40)));
            g2.fill(dot);
        }
    }

    private static Color particleColor(final GameEngine.ParticleKind kind) {
        if (kind == null) {
            return NEON_EMERALD;
        }
        switch (kind) {
            case DASH:
                return NEON_CYAN;
            case PICKUP:
                return NEON_EMERALD;
            case HIT:
                return NEON_RED;
            case ORB_BOUNCE:
                return NEON_MAGENTA;
            case PLAYER_DEATH:
                return NEON_AMBER;
            default:
                return NEON_EMERALD;
        }
    }

    private static void drawShards(final Graphics2D g2, final List<GameEngine.Shard> shards) {
        if (shards == null || shards.isEmpty()) {
            return;
        }
        for (final GameEngine.Shard s : shards) {
            final double r = s.radius();
            final double pulse = 0.85 + 0.15 * Math.sin(s.phase());
            final double rr = r * pulse;

            // Diamond shape.
            final Path2D diamond = new Path2D.Double();
            diamond.moveTo(s.x(), s.y() - rr);
            diamond.lineTo(s.x() + rr, s.y());
            diamond.lineTo(s.x(), s.y() + rr);
            diamond.lineTo(s.x() - rr, s.y());
            diamond.closePath();

            neonStroke(g2, diamond, NEON_EMERALD, NEON_EMERALD_DIM, 2.0f);

            // Inner bright core.
            final Ellipse2D core = new Ellipse2D.Double(s.x() - rr * 0.35, s.y() - rr * 0.35, rr * 0.7, rr * 0.7);
            g2.setColor(withAlpha(NEON_EMERALD, 200));
            g2.fill(core);
        }
    }

    private static void drawOrbs(final Graphics2D g2, final List<GameEngine.Orb> orbs) {
        if (orbs == null || orbs.isEmpty()) {
            return;
        }
        for (final GameEngine.Orb o : orbs) {
            final double r = o.radius();
            final Ellipse2D circle = new Ellipse2D.Double(o.x() - r, o.y() - r, r * 2.0, r * 2.0);
            neonStroke(g2, circle, NEON_MAGENTA, new Color(120, 20, 90), 2.2f);

            // Motion streak opposite velocity.
            final double speed = Math.hypot(o.vx(), o.vy());
            if (speed > 1.0) {
                final double nx = o.vx() / speed;
                final double ny = o.vy() / speed;
                final double tail = Math.min(28.0, speed * 0.6);
                final Line2D streak = new Line2D.Double(
                        o.x() - nx * tail, o.y() - ny * tail, o.x(), o.y());
                g2.setStroke(new BasicStroke(2.0f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.setColor(withAlpha(NEON_MAGENTA, 110));
                g2.draw(streak);
            }
        }
    }

    private static void drawChasers(final Graphics2D g2, final List<GameEngine.Chaser> chasers) {
        if (chasers == null || chasers.isEmpty()) {
            return;
        }
        for (final GameEngine.Chaser c : chasers) {
            final double r = c.radius();
            // Triangle pointing toward player.
            final double angle = Math.atan2(c.dirY(), c.dirX());
            final double tipX = c.x() + Math.cos(angle) * r * 1.3;
            final double tipY = c.y() + Math.sin(angle) * r * 1.3;
            final double backAngle = angle + Math.PI;
            final double spread = Math.PI * 0.72;
            final double leftX = c.x() + Math.cos(backAngle + spread * 0.5) * r;
            final double leftY = c.y() + Math.sin(backAngle + spread * 0.5) * r;
            final double rightX = c.x() + Math.cos(backAngle - spread * 0.5) * r;
            final double rightY = c.y() + Math.sin(backAngle - spread * 0.5) * r;

            final Path2D tri = new Path2D.Double();
            tri.moveTo(tipX, tipY);
            tri.lineTo(leftX, leftY);
            tri.lineTo(rightX, rightY);
            tri.closePath();

            neonStroke(g2, tri, NEON_AMBER, new Color(120, 80, 10), 2.0f);
        }
    }

    private static void drawPlayer(final Graphics2D g2, final GameEngine.RenderSnapshot snap) {
        final double x = snap.playerX();
        final double y = snap.playerY();
        final double r = snap.playerRadius();

        // Invulnerability halo during dash.
        if (snap.playerInvulnerable()) {
            final double haloR = r * 2.4;
            final Ellipse2D halo = new Ellipse2D.Double(x - haloR, y - haloR, haloR * 2.0, haloR * 2.0);
            g2.setStroke(new BasicStroke(2.0f));
            g2.setColor(withAlpha(NEON_CYAN, 150));
            g2.draw(halo);
        }

        // Player body: bright emerald ring + core.
        final Ellipse2D body = new Ellipse2D.Double(x - r, y - r, r * 2.0, r * 2.0);
        neonStroke(g2, body, NEON_EMERALD, NEON_EMERALD_DIM, 2.6f);

        final double coreR = r * 0.45;
        final Ellipse2D core = new Ellipse2D.Double(x - coreR, y - coreR, coreR * 2.0, coreR * 2.0);
        g2.setColor(withAlpha(NEON_EMERALD, 230));
        g2.fill(core);

        // Direction indicator (facing vector).
        final double facing = snap.playerFacing();
        final double fx = x + Math.cos(facing) * r * 1.5;
        final double fy = y + Math.sin(facing) * r * 1.5;
        final Line2D nose = new Line2D.Double(x, y, fx, fy);
        g2.setStroke(new BasicStroke(2.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.setColor(NEON_CYAN);
        g2.draw(nose);
    }

    // ------------------------------------------------------------------
    // HUD
    // ------------------------------------------------------------------

    private static void drawHud(final Graphics2D g2, final GameEngine.RenderSnapshot snap,
                                final int w, final int h) {
        final int pad = 18;

        // Top-left: Score + Wave.
        g2.setFont(FONT_HUD);
        g2.setColor(HUD_TEXT);
        g2.drawString("SCORE " + snap.score(), pad, pad + 18);

        g2.setFont(FONT_HUD_SMALL);
        g2.setColor(HUD_DIM);
        g2.drawString("WAVE " + snap.wave(), pad, pad + 40);

        // Top-right: Combo multiplier (scales with value).
        final int combo = snap.combo();
        final float comboScale = 1.0f + Math.min(0.6f, combo * 0.04f);
        final Font comboFont = FONT_COMBO.deriveFont(FONT_COMBO.getSize2D() * comboScale);
        g2.setFont(comboFont);
        final String comboText = "x" + combo;
        final FontMetrics fm = g2.getFontMetrics();
        final int comboW = fm.stringWidth(comboText);
        final Color comboColor = combo >= 8 ? NEON_AMBER : (combo >= 4 ? NEON_CYAN : NEON_EMERALD);
        g2.setColor(comboColor);
        g2.drawString(comboText, w - pad - comboW, pad + 22);

        g2.setFont(FONT_HUD_SMALL);
        g2.setColor(HUD_DIM);
        final String comboLabel = "COMBO";
        final int labelW = g2.getFontMetrics().stringWidth(comboLabel);
        g2.drawString(comboLabel, w - pad - labelW, pad + 40);

        // Bottom-center: Dash meter.
        final double dashReady = clamp01(snap.dashCooldownRatio());
        final int meterW = 220;
        final int meterH = 12;
        final int meterX = (w - meterW) / 2;
        final int meterY = h - pad - meterH;

        // Track.
        g2.setColor(new Color(30, 50, 44, 200));
        g2.fill(new Rectangle2D.Double(meterX, meterY, meterW, meterH));

        // Fill (ready fraction).
        final int fillW = (int) Math.round(meterW * dashReady);
        final Color dashColor = dashReady >= 0.999 ? NEON_CYAN : NEON_EMERALD_DIM;
        g2.setColor(dashColor);
        g2.fill(new Rectangle2D.Double(meterX, meterY, fillW, meterH));

        // Border.
        g2.setStroke(new BasicStroke(1.6f));
        g2.setColor(withAlpha(NEON_CYAN, 180));
        g2.draw(new Rectangle2D.Double(meterX, meterY, meterW, meterH));

        // Label.
        g2.setFont(FONT_HUD_SMALL);
        g2.setColor(HUD_DIM);
        final String dashLabel = dashReady >= 0.999 ? "DASH READY [SPACE]" : "DASH CHARGING";
        final int dlW = g2.getFontMetrics().stringWidth(dashLabel);
        g2.drawString(dashLabel, (w - dlW) / 2, meterY - 6);
    }

    // ------------------------------------------------------------------
    // Overlays
    // ------------------------------------------------------------------

    private static void drawPauseOverlay(final Graphics2D g2, final int w, final int h) {
        g2.setColor(OVERLAY_DIM);
        g2.fillRect(0, 0, w, h);
        drawCenteredText(g2, "PAUSED", FONT_TITLE, NEON_CYAN, w, h / 2 - 10);
        drawCenteredText(g2, "Press P to resume", FONT_SUBTITLE, HUD_TEXT, w, h / 2 + 34);
    }

    private static void drawGameOverOverlay(final Graphics2D g2, final GameEngine.RenderSnapshot snap,
                                            final int w, final int h) {
        g2.setColor(OVERLAY_DIM);
        g2.fillRect(0, 0, w, h);
        drawCenteredText(g2, "GAME OVER", FONT_TITLE, NEON_RED, w, h / 2 - 40);
        drawCenteredText(g2, "SCORE " + snap.score() + "   WAVE " + snap.wave(),
                FONT_SUBTITLE, HUD_TEXT, w, h / 2 + 6);
        drawCenteredText(g2, "Press R to restart", FONT_SUBTITLE, NEON_EMERALD, w, h / 2 + 44);
    }

    private static void drawCenteredText(final Graphics2D g2, final String text, final Font font,
                                         final Color color, final int w, final int baselineY) {
        g2.setFont(font);
        g2.setColor(color);
        final FontMetrics fm = g2.getFontMetrics();
        final int textW = fm.stringWidth(text);
        g2.drawString(text, (w - textW) / 2, baselineY);
    }

    // ------------------------------------------------------------------
    // Math helpers
    // ------------------------------------------------------------------

    private static float clamp01(final double v) {
        if (v <= 0.0) {
            return 0.0f;
        }
        if (v >= 1.0) {
            return 1.0f;
        }
        return (float) v;
    }
}
// === [MESH-SEAM: SECTION 2 END] ===