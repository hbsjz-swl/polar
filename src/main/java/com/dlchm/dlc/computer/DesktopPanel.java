package com.dlchm.dlc.computer;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.swing.*;

/** Non-focusable review surface: keep the target application in front. */
final class DesktopPanel {
    private DesktopPanel() {}

    static AppGrants.Decision approve(
            String summary, BufferedImage preview, AppGrants.App app, java.util.function.BooleanSupplier stopped)
            throws Exception {
        CompletableFuture<AppGrants.Decision> answer = new CompletableFuture<>();
        JWindow[] holder = new JWindow[1];
        try {
            SwingUtilities.invokeAndWait(
                    () -> {
                        var window = holder[0] = new JWindow();
                        window.setFocusableWindowState(false);
                        window.setAutoRequestFocus(false);
                        window.setAlwaysOnTop(true);
                        JPanel panel = new JPanel(new BorderLayout(8, 8));
                        panel.setBorder(
                                BorderFactory.createCompoundBorder(
                                        BorderFactory.createLineBorder(new Color(28, 115, 115), 2),
                                        BorderFactory.createEmptyBorder(14, 14, 14, 14)));
                        panel.add(
                                new JLabel("Polar   ·   Computer Use     /     双击 Esc 停止"),
                                BorderLayout.NORTH);
                        JPanel content = new JPanel(new BorderLayout(6, 6));
                        if (preview != null) {
                            double scale =
                                    Math.min(
                                            1,
                                            Math.min(
                                                    640.0 / preview.getWidth(),
                                                    330.0 / preview.getHeight()));
                            content.add(
                                    new JLabel(
                                            new ImageIcon(
                                                    preview.getScaledInstance(
                                                            Math.max(
                                                                    1,
                                                                    (int)
                                                                            (preview.getWidth()
                                                                                    * scale)),
                                                            Math.max(
                                                                    1,
                                                                    (int)
                                                                            (preview.getHeight()
                                                                                    * scale)),
                                                            Image.SCALE_FAST))),
                                    BorderLayout.NORTH);
                        }
                        var description =
                                new JTextArea(summary, Math.min(7, 2 + summary.length() / 50), 46);
                        description.setEditable(false);
                        description.setLineWrap(true);
                        description.setWrapStyleWord(true);
                        content.add(new JScrollPane(description));
                        if (app != null) {
                            var scope = new JTextArea("应用授权包括控制该软件的所有窗口，以及向下列服务发送画面和控件。"
                                    + "「始终允许」跨任务和重启生效，可用 /computer permissions 查看并撤销。\n"
                                    + app.description().replaceAll("[\\p{Cc}\\p{Cf}]", " "), 4, 46);
                            scope.setEditable(false);
                            scope.setLineWrap(true);
                            scope.setWrapStyleWord(true);
                            scope.setForeground(new Color(151, 68, 12));
                            scope.setBackground(new Color(255, 246, 225));
                            content.add(new JScrollPane(scope), BorderLayout.SOUTH);
                        }
                        panel.add(content);
                        var buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
                        JButton cancel = new JButton("拒绝并停止"), ok = new JButton("仅允许本次");
                        cancel.addActionListener(e -> answer.complete(AppGrants.Decision.DENY));
                        ok.addActionListener(e -> answer.complete(AppGrants.Decision.ONCE));
                        buttons.add(cancel);
                        buttons.add(ok);
                        if (app != null) {
                            JButton task = new JButton("本任务允许此应用");
                            JButton always = new JButton("始终允许此应用");
                            task.addActionListener(e -> answer.complete(AppGrants.Decision.TASK));
                            always.addActionListener(e -> answer.complete(AppGrants.Decision.ALWAYS));
                            buttons.add(task);
                            buttons.add(always);
                        }
                        panel.add(buttons, BorderLayout.SOUTH);
                        window.setContentPane(panel);
                        window.pack();
                        window.setLocationRelativeTo(null);
                        window.setVisible(true);
                    });
            long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            while (!answer.isDone() && !stopped.getAsBoolean() && System.nanoTime() < end)
                Thread.sleep(35);
            return stopped.getAsBoolean() ? AppGrants.Decision.DENY : answer.getNow(AppGrants.Decision.DENY);
        } finally {
            SwingUtilities.invokeLater(
                    () -> {
                        if (holder[0] != null) holder[0].dispose();
                    });
        }
    }

    static void mark(Rectangle box, String label, java.util.function.BooleanSupplier stopped)
            throws Exception {
        JWindow[] holder = new JWindow[1];
        try {
            SwingUtilities.invokeAndWait(
                    () -> {
                        var w = holder[0] = new JWindow();
                        w.setFocusableWindowState(false);
                        w.setAlwaysOnTop(true);
                        w.setBackground(new Color(0, 0, 0, 0));
                        w.setBounds(
                                box.x, box.y, Math.max(200, box.width), Math.max(32, box.height));
                        w.setContentPane(
                                new JComponent() {
                                    protected void paintComponent(Graphics g) {
                                        Graphics2D pen = (Graphics2D) g;
                                        pen.setColor(new Color(0, 156, 146));
                                        pen.setStroke(new BasicStroke(4));
                                        pen.drawRoundRect(
                                                2,
                                                2,
                                                Math.max(1, box.width - 4),
                                                Math.max(1, box.height - 4),
                                                10,
                                                10);
                                        pen.fillRoundRect(0, 0, getWidth(), 24, 8, 8);
                                        pen.setColor(Color.WHITE);
                                        pen.drawString(label, 6, 17);
                                    }
                                });
                        w.setVisible(true);
                    });
            for (int i = 0; i < 40 && !stopped.getAsBoolean(); i++) Thread.sleep(50);
        } finally {
            SwingUtilities.invokeLater(
                    () -> {
                        if (holder[0] != null) holder[0].dispose();
                    });
        }
    }
}
