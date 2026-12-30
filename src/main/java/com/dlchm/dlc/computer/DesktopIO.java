package com.dlchm.dlc.computer;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

interface DesktopIO {
    Rectangle[] displays();

    Point pointer();

    BufferedImage createScreenCapture(Rectangle area);

    void mouseMove(int x, int y);

    void mousePress(int mask);

    void mouseRelease(int mask);

    void mouseWheel(int lines);

    void keyPress(int code);

    void keyRelease(int code);

    boolean approve(String description, BufferedImage image, BooleanSupplier stopped)
            throws Exception;

    final class Local extends Robot implements DesktopIO {
        Local() throws AWTException {
            super();
        }

        public Point pointer() {
            return MouseInfo.getPointerInfo().getLocation();
        }

        public Rectangle[] displays() {
            return Arrays.stream(
                            GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())
                    .map(device -> device.getDefaultConfiguration().getBounds())
                    .toArray(Rectangle[]::new);
        }

        public boolean approve(String description, BufferedImage image, BooleanSupplier stopped)
                throws Exception {
            return DesktopPanel.approve(description, image, stopped);
        }
    }
}
