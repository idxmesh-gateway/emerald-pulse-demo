// === [MESH-SEAM: SECTION 1 START — FRAME HARNESS: MAIN, DOUBLE-BUFFERED PANEL, 60 FPS PUMP AND SHUTDOWN] ===
// PSEUDO-BLUEPRINT:
//   main(String[] args):
//     - SwingUtilities.invokeLater(() -> new EmeraldPulseFrame().launch())
//   EmeraldPulseFrame (extends JFrame):
//     - constructs GameEngine (single-writer simulation owner)
//     - constructs GamePanel (double-buffered JPanel, holds engine + renderer)
//     - configures JFrame: title, non-resizable, close op, pack, center, visible
//     - installs WindowListener: windowClosing -> shutdown(); windowDeactivated -> engine.setFocusPaused(true);
//       windowActivated -> engine.setFocusPaused(false)
//     - installs KeyAdapter on panel: keyPressed -> engine.onKeyDown(code) (held-set + edge latches, ignores OS repeat),
//       keyReleased -> engine.onKeyUp(code)
//     - creates javax.swing.Timer(16ms) -> panel.tickAndRepaint(); starts it
//     - shutdown(): stops Timer, engine.shutdown(), dispose(), System.exit(0) guarded by AtomicBoolean
//   GamePanel (extends JPanel):
//     - setDoubleBuffered(true), setFocusable(true), requestFocusInWindow on addNotify
//     - paintComponent(Graphics g): Graphics2D hints (antialias, stroke pure), delegates to renderer.render(g2, engine.snapshot())
//     - tickAndRepaint(): engine.step(); repaint()
//   Notes: Timer is the 60 FPS pump; engine owns fixed-timestep accumulator internally (Section 2 of GameEngine).
//          Focus loss gates accumulator via engine.setFocusPaused(true) so no spiral-of-death while unfocused.

package com.idxmesh.arcade;

import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Emerald Pulse — Swing frame harness.
 *
 * <p>Owns the top-level window, the double-buffered render panel, the 60 FPS Swing
 * {@link Timer} pump, keyboard event translation into the engine's held-key set and
 * one-shot edge latches, focus-loss accumulator gating, and clean shutdown on
 * {@code windowClosing}.</p>
 *
 * <p>This class is intentionally thin: all simulation lives in {@link GameEngine}
 * (single-writer fixed-timestep). This harness only pumps frames and forwards input.</p>
 */
public final class EmeraldPulseFrame extends JFrame {

    /** Target frame period in milliseconds (~60 FPS). */
    private static final int FRAME_PERIOD_MS = 16;

    /** Logical playfield dimensions (pixels). */
    private static final int PLAYFIELD_WIDTH = 960;
    private static final int PLAYFIELD_HEIGHT = 640;

    /** Single-writer simulation engine. */
    private final GameEngine engine;

    /** Double-buffered render surface. */
    private final GamePanel panel;

    /** 60 FPS pump. */
    private final Timer frameTimer;

    /** Guards against double shutdown (windowClosing + dispose races). */
    private final AtomicBoolean shutdownDone = new AtomicBoolean(false);

    /**
     * Constructs the frame, panel, engine, and 60 FPS timer.
     * Must be called on the Swing EDT.
     */
    public EmeraldPulseFrame() {
        super("Emerald Pulse");

        this.engine = new GameEngine(PLAYFIELD_WIDTH, PLAYFIELD_HEIGHT);
        this.panel = new GamePanel(engine, PLAYFIELD_WIDTH, PLAYFIELD_HEIGHT);

        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        setResizable(false);
        setContentPane(panel);
        pack();
        setLocationRelativeTo(null);

        // Translate Swing key events into engine held-set + edge latches.
        // keyPressed fires repeatedly under OS key-repeat; the engine's edge
        // latches are idempotent per physical press, so repeats are harmless.
        panel.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                engine.onKeyDown(e.getKeyCode());
            }

            @Override
            public void keyReleased(KeyEvent e) {
                engine.onKeyUp(e.getKeyCode());
            }
        });

        // Focus gating: pause the accumulator while unfocused to avoid catch-up bursts.
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                shutdown();
            }

            @Override
            public void windowDeactivated(WindowEvent e) {
                engine.setFocusPaused(true);
            }

            @Override
            public void windowActivated(WindowEvent e) {
                engine.setFocusPaused(false);
                panel.requestFocusInWindow();
            }
        });

        // 60 FPS pump: each tick advances the engine one frame and repaints.
        this.frameTimer = new Timer(FRAME_PERIOD_MS, evt -> panel.tickAndRepaint());
        this.frameTimer.setCoalesce(true);
        this.frameTimer.setRepeats(true);
    }

    /**
     * Shows the window, focuses the panel, and starts the 60 FPS pump.
     * Must be called on the Swing EDT.
     */
    public void launch() {
        setVisible(true);
        panel.requestFocusInWindow();
        frameTimer.start();
    }

    /**
     * Clean shutdown: stop the timer, shut down the engine, dispose the window,
     * and exit the JVM. Idempotent.
     */
    public void shutdown() {
        if (!shutdownDone.compareAndSet(false, true)) {
            return;
        }
        frameTimer.stop();
        engine.shutdown();
        dispose();
        System.exit(0);
    }

    /**
     * Entry point. Boots the frame on the Swing EDT.
     *
     * @param args ignored
     */
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            EmeraldPulseFrame frame = new EmeraldPulseFrame();
            frame.launch();
        });
    }

    /**
     * Double-buffered render panel. Owns the paint path and the per-frame tick.
     */
    private static final class GamePanel extends JPanel {

        private final GameEngine engine;
        private final int width;
        private final int height;

        GamePanel(GameEngine engine, int width, int height) {
            this.engine = engine;
            this.width = width;
            this.height = height;
            setDoubleBuffered(true);
            setFocusable(true);
            setBackground(Color.BLACK);
            setPreferredSize(new Dimension(width, height));
        }

        @Override
        public void addNotify() {
            super.addNotify();
            requestFocusInWindow();
        }

        /**
         * Advances the engine one frame and schedules a repaint.
         * Called by the 60 FPS Swing Timer on the EDT.
         */
        void tickAndRepaint() {
            engine.step();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(
                        RenderingHints.KEY_ANTIALIASING,
                        RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(
                        RenderingHints.KEY_STROKE_CONTROL,
                        RenderingHints.VALUE_STROKE_PURE);
                g2.setRenderingHint(
                        RenderingHints.KEY_RENDERING,
                        RenderingHints.VALUE_RENDER_QUALITY);
                engine.render(g2, width, height);
            } finally {
                g2.dispose();
            }
        }
    }
}
// === [MESH-SEAM: SECTION 1 END] ===