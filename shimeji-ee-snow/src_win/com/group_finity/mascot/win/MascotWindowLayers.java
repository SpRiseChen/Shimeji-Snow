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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.SwingUtilities;

import com.group_finity.mascot.environment.WindowTitleRules;
import com.group_finity.mascot.environment.WindowSpots;
import com.group_finity.mascot.ui.SettingsFrame;
import com.group_finity.mascot.win.jna.Dwmapi;
import com.group_finity.mascot.win.jna.Gdi32;
import com.group_finity.mascot.win.jna.RECT;
import com.group_finity.mascot.win.jna.User32;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

/** Let active or unobstructed matching windows show through the mascot HWNDs.
 * The external windows retain their own activation, stacking order and topmost flags. */
final class MascotWindowLayers {
    private static final User32 USER = User32.INSTANCE;
    private static final int OWN_PROCESS = (int) ProcessHandle.current().pid();
    private static final Area EMPTY = new Area();
    // Published physical screen coordinates. Published areas are never mutated.
    private static volatile Area covered = EMPTY;
    private static volatile Set<Pointer> topmost = Set.of();
    private static final AtomicBoolean queued = new AtomicBoolean();
    // Only accessed on the EDT. Restore mascot windows we explicitly lowered when focus changes.
    private static Pointer appliedTopmost;
    private static final Set<Window> lowered = Collections.newSetFromMap(new WeakHashMap<>());

    static void refresh(WindowTitleRules rules, Pointer foreground) {
        if (!rules.hasAboveMascots()) {
            publish(EMPTY, Set.of());
            return;
        }
        // EnumWindows walks front to back. A background match either qualifies as a whole
        // or contributes nothing; never turn the exposed strip of a covered window into a mask.
        List<Surface> above = new ArrayList<>();
        Area next = new Area();
        Set<Pointer> nativeTargets = new HashSet<>();
        int tolerance = WindowSpots.aboveMascotsEdgeTolerance();
        IntByReference pid = new IntByReference();
        IntByReference cloaked = new IntByReference();
        USER.EnumWindows((hwnd, unused) -> {
            if (USER.IsWindowVisible(hwnd) == 0 || USER.IsIconic(hwnd) != 0
                    || USER.GetWindowThreadProcessId(hwnd, pid) == 0) return true;
            if (Dwmapi.INSTANCE.DwmGetWindowAttribute(hwnd, Dwmapi.DWMWA_CLOAKED, cloaked, Integer.BYTES) == 0
                    && cloaked.getValue() != 0) return true;
            boolean own = pid.getValue() == OWN_PROCESS;
            // Our undecorated mascot windows, fragments and bubbles cannot cover their own target.
            // A normal Shimeji settings dialog can. Avoid synchronous WM_GETTEXT to our UI thread.
            if (own && (USER.GetWindowLongW(hwnd, User32.GWL_STYLE) & User32.WS_CAPTION) != User32.WS_CAPTION)
                return true;
            boolean listed = !own && rules.appearsAboveMascots(WindowsEnvironment.getTitle(hwnd));
            int style = USER.GetWindowLongW(hwnd, User32.GWL_EXSTYLE);
            int overlay = User32.WS_EX_LAYERED | User32.WS_EX_TRANSPARENT;
            if (!listed && (style & overlay) == overlay) return true;
            Surface surface = new Surface(hwnd);
            if (listed && !surface.bounds().isEmpty() && (hwnd.equals(foreground) || !surface.coveredBy(above, tolerance))) {
                if ((style & User32.WS_EX_TOPMOST) != 0) nativeTargets.add(hwnd);
                else next.add(surface.shape());
            }
            above.add(surface);
            return true;
        }, null);
        publish(next, Set.copyOf(nativeTargets));
    }

    private static boolean isTopmost(Pointer window) {
        return (USER.GetWindowLongW(window, User32.GWL_EXSTYLE) & User32.WS_EX_TOPMOST) != 0;
    }

    private static final class Surface {
        private final Pointer hwnd;
        private final RECT raw = new RECT();
        private Rectangle bounds;
        private Area shape;

        Surface(Pointer hwnd) {
            this.hwnd = hwnd;
        }

        Rectangle bounds() {
            if (bounds == null)
                bounds = USER.GetWindowRect(hwnd, raw) == 0 ? new Rectangle() : frameBounds(hwnd, raw);
            return bounds;
        }

        Area shape() {
            if (shape == null) shape = outline(hwnd, raw, bounds());
            return shape;
        }

        boolean coveredBy(List<Surface> above, int tolerance) {
            for (Surface other : above) {
                Rectangle overlap = bounds().intersection(other.bounds());
                if (overlap.width <= tolerance || overlap.height <= tolerance) continue;
                Area intersection = new Area(shape());
                intersection.intersect(other.shape());
                overlap = intersection.getBounds();
                if (overlap.width > tolerance && overlap.height > tolerance) return true;
            }
            return false;
        }
    }

    private static Rectangle frameBounds(Pointer hwnd, RECT raw) {
        RECT frame = new RECT();
        if (Dwmapi.INSTANCE.DwmGetWindowAttribute(hwnd, Dwmapi.DWMWA_EXTENDED_FRAME_BOUNDS, frame, frame.size()) != 0)
            frame = raw;
        return new Rectangle(frame.left, frame.top, frame.Width(), frame.Height());
    }

    private static Area outline(Pointer hwnd, RECT raw, Rectangle bounds) {
        Area area = new Area(bounds);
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

    private static void publish(Area next, Set<Pointer> targets) {
        if (targets.isEmpty() && topmost.isEmpty() && covered.equals(next)) return;
        covered = next;
        topmost = targets;
        if (!queued.compareAndSet(false, true)) return;
        SwingUtilities.invokeLater(() -> {
            queued.set(false);
            Set<Pointer> pending = topmost;
            List<Pointer> order = pending.isEmpty() ? List.of() : zOrder();
            List<Pointer> eligible = order.stream().filter(pending::contains).filter(MascotWindowLayers::isTopmost).toList();
            Pointer lowest = eligible.isEmpty() ? null : eligible.getLast();
            if (appliedTopmost != null && !appliedTopmost.equals(lowest)) {
                restoreLoweredWindows();
                if (lowest != null) order = zOrder();
            }
            appliedTopmost = lowest;
            int targetIndex = lowest == null ? -1 : order.indexOf(lowest);
            int settingsIndex = lowest == null ? -1 : order.indexOf(eligible.getFirst());
            for (Window window : Window.getWindows()) {
                if (!window.isShowing()) continue;
                if (window instanceof WindowsTranslucentWindow mascot) mascot.refreshWindowMasks();
                if (targetIndex < 0) continue;
                Pointer hwnd = Native.getComponentPointer(window);
                int index = order.indexOf(hwnd);
                if (index < 0) continue;
                if (WindowsTranslucentWindow.isMascotLayer(window) && index < targetIndex) {
                    if (placeAfter(hwnd, lowest)) lowered.add(window);
                } else if (window instanceof SettingsFrame && settingsIndex >= 0 && index > settingsIndex) {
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
