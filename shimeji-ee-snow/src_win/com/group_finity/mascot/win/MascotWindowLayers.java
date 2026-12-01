package com.group_finity.mascot.win;

import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.SwingUtilities;

import com.group_finity.mascot.environment.WindowTitleRules;
import com.group_finity.mascot.ui.SettingsFrame;
import com.group_finity.mascot.win.jna.Dwmapi;
import com.group_finity.mascot.win.jna.Gdi32;
import com.group_finity.mascot.win.jna.RECT;
import com.group_finity.mascot.win.jna.User32;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

/** Let the matching foreground window show through the mascot HWNDs.
 * The external windows retain their own activation, stacking order and topmost flags. */
final class MascotWindowLayers {
    private static final User32 USER = User32.INSTANCE;
    private static final int OWN_PROCESS = (int) ProcessHandle.current().pid();
    private static final Area EMPTY = new Area();
    // Published physical screen coordinates. Published areas are never mutated.
    private static volatile Area covered = EMPTY;
    private static volatile Pointer topmost;
    private static final AtomicBoolean queued = new AtomicBoolean();
    // Only accessed on the EDT. Restore mascot windows we explicitly lowered when focus changes.
    private static Pointer appliedTopmost;
    private static final Set<Window> lowered = Collections.newSetFromMap(new WeakHashMap<>());

    static void refresh(WindowTitleRules rules, Pointer foreground) {
        if (!rules.hasAboveMascots() || foreground == null || USER.IsWindowVisible(foreground) == 0
                || USER.IsIconic(foreground) != 0) {
            publish(EMPTY, null);
            return;
        }
        IntByReference pid = new IntByReference();
        if (USER.GetWindowThreadProcessId(foreground, pid) == 0 || pid.getValue() == OWN_PROCESS
                || !rules.appearsAboveMascots(WindowsEnvironment.getTitle(foreground))) {
            publish(EMPTY, null);
        } else if (isTopmost(foreground)) {
            // Preserve per-pixel alpha for a foreground window already in the native topmost band.
            publish(EMPTY, foreground);
        } else {
            publish(outline(foreground), null);
        }
    }

    private static boolean isTopmost(Pointer window) {
        return (USER.GetWindowLongW(window, User32.GWL_EXSTYLE) & User32.WS_EX_TOPMOST) != 0;
    }

    private static Area outline(Pointer hwnd) {
        RECT raw = new RECT();
        if (USER.GetWindowRect(hwnd, raw) == 0) return new Area();
        RECT frame = new RECT();
        if (Dwmapi.INSTANCE.DwmGetWindowAttribute(hwnd, Dwmapi.DWMWA_EXTENDED_FRAME_BOUNDS, frame, frame.size()) != 0)
            frame = raw;
        Area area = new Area(new Rectangle(frame.left, frame.top, frame.Width(), frame.Height()));
        // Explicitly shaped windows can have holes. Window regions use the untrimmed HWND origin.
        Pointer region = Gdi32.INSTANCE.CreateRectRgn(0, 0, 0, 0);
        if (region != null) {
            try {
                if (USER.GetWindowRgn(hwnd, region) != User32.ERROR) {
                    int bytes = Gdi32.INSTANCE.GetRegionData(region, 0, null);
                    if (bytes >= 32) try (Memory data = new Memory(bytes)) {
                        if (Gdi32.INSTANCE.GetRegionData(region, bytes, data) == bytes) {
                            Path2D shaped = new Path2D.Double();
                            int offset = data.getInt(0); // RGNDATAHEADER.dwSize, followed by RECTs
                            for (int n = 0; n < data.getInt(8); n++, offset += 16) {
                                int x = data.getInt(offset), y = data.getInt(offset + 4);
                                shaped.append(new Rectangle(raw.left + x, raw.top + y,
                                        data.getInt(offset + 8) - x, data.getInt(offset + 12) - y), false);
                            }
                            area.intersect(new Area(shaped));
                        }
                    }
                }
            } finally {
                Gdi32.INSTANCE.DeleteObject(region);
            }
        }
        return area;
    }

    private static void publish(Area next, Pointer target) {
        if (target == null && topmost == null && covered.equals(next)) return;
        covered = next;
        topmost = target;
        if (!queued.compareAndSet(false, true)) return;
        SwingUtilities.invokeLater(() -> {
            queued.set(false);
            Pointer active = topmost;
            if (active != null && (!active.equals(USER.GetForegroundWindow()) || !isTopmost(active))) active = null;
            if (appliedTopmost != null && !appliedTopmost.equals(active)) {
                restoreLoweredWindows();
            }
            appliedTopmost = active;
            List<Pointer> order = active == null ? List.of() : zOrder();
            int targetIndex = active == null ? -1 : order.indexOf(active);
            for (Window window : Window.getWindows()) {
                if (!window.isShowing()) continue;
                if (window instanceof WindowsTranslucentWindow mascot) mascot.refreshWindowMasks();
                if (targetIndex < 0) continue;
                Pointer hwnd = Native.getComponentPointer(window);
                int index = order.indexOf(hwnd);
                if (index < 0) continue;
                if (WindowsTranslucentWindow.isMascotLayer(window) && index < targetIndex) {
                    if (placeAfter(hwnd, active)) lowered.add(window);
                } else if (window instanceof SettingsFrame && index > targetIndex) {
                    placeAfter(hwnd, Pointer.createConstant(-1L)); // HWND_TOPMOST
                }
            }
        });
    }

    private static List<Pointer> zOrder() {
        List<Pointer> order = new ArrayList<>();
        USER.EnumWindows((hwnd, unused) -> { order.add(hwnd); return true; }, null);
        return order;
    }

    private static boolean placeAfter(Pointer hwnd, Pointer after) {
        return USER.SetWindowPos(hwnd, after, 0, 0, 0, 0,
                User32.SWP_NOSIZE | User32.SWP_NOMOVE | User32.SWP_NOACTIVATE | User32.SWP_NOOWNERZORDER) != 0;
    }

    private static void restoreLoweredWindows() {
        if (!lowered.isEmpty() && isTopmost(appliedTopmost)) {
            List<Pointer> order = zOrder();
            int index = order.indexOf(appliedTopmost);
            if (index >= 0) {
                Pointer before = index == 0 ? Pointer.createConstant(-1L) : order.get(index - 1);
                for (Window window : lowered) {
                    if (!window.isShowing()) continue;
                    Pointer hwnd = Native.getComponentPointer(window);
                    if (order.indexOf(hwnd) > index) placeAfter(hwnd, before);
                }
            }
        }
        lowered.clear();
    }

    /** Each monitor fragment has its own HWND and local scale. Applying the same shape to its
     * native window clips both drawing and hit testing, even while the mascot is stationary. */
    static final class Mask extends ComponentAdapter {
        private Area applied;

        @Override public void componentMoved(ComponentEvent event) { apply((Window) event.getComponent()); }
        @Override public void componentResized(ComponentEvent event) { apply((Window) event.getComponent()); }
        @Override public void componentShown(ComponentEvent event) { apply((Window) event.getComponent()); }

        void apply(Window window) {
            Area mask = covered;
            if (!window.isShowing() || (applied == null && mask.isEmpty())) return;
            Area visible = null;
            RECT raw = new RECT();
            if (!mask.isEmpty() && USER.GetWindowRect(Native.getComponentPointer(window), raw) != 0) {
                Rectangle bounds = new Rectangle(raw.left, raw.top, raw.Width(), raw.Height());
                if (mask.intersects(bounds)) {
                    visible = new Area(bounds);
                    visible.subtract(mask);
                    var scale = window.getGraphicsConfiguration().getDefaultTransform();
                    AffineTransform local = AffineTransform.getScaleInstance(1 / scale.getScaleX(), 1 / scale.getScaleY());
                    local.translate(-raw.left, -raw.top);
                    visible.transform(local);
                }
            }
            if (visible == null ? applied == null : visible.equals(applied)) return;
            // The Windows AWT peer treats a zero-sized shape as "remove region".
            // A nonempty region outside the HWND clips all pixels and mouse hits.
            window.setShape(visible != null && visible.isEmpty() ? new Rectangle(-2, -2, 1, 1) : visible);
            applied = visible;
        }
    }
}
