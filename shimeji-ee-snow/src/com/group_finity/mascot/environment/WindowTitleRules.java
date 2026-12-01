package com.group_finity.mascot.environment;

import java.util.Arrays;
import java.util.List;

import com.group_finity.mascot.config.Settings;

/** Window titles use the same case-sensitive substring syntax in all four lists. */
public final class WindowTitleRules {
    public static final String FULLSCREEN_KEY = "FullscreenWindowWhitelist";
    public static final String ABOVE_MASCOTS_KEY = "AboveMascotsWindowWhitelist";

    private static volatile WindowTitleRules current = new WindowTitleRules(Settings.getInstance());

    private final List<String> allowed;
    private final List<String> blocked;
    private final List<String> fullscreen;
    private final List<String> aboveMascots;

    private WindowTitleRules(Settings settings) {
        allowed = entries(settings, "InteractiveWindows");
        blocked = entries(settings, "InteractiveWindowsBlacklist");
        fullscreen = entries(settings, FULLSCREEN_KEY);
        aboveMascots = entries(settings, ABOVE_MASCOTS_KEY);
    }

    public static WindowTitleRules current() {
        return current;
    }

    public static void reload() {
        current = new WindowTitleRules(Settings.getInstance());
    }

    private static List<String> entries(Settings settings, String key) {
        return Arrays.stream(settings.get(key, "").split("/"))
                .filter(entry -> !entry.trim().isEmpty()).toList();
    }

    private static boolean matches(List<String> entries, String title) {
        for (String entry : entries) {
            if (title.contains(entry)) return true;
        }
        return false;
    }

    public boolean allowsInteraction(String title) {
        if (title.isEmpty() || title.equals("Program Manager") || matches(blocked, title)
                || keepsMascotsVisible(title) || appearsAboveMascots(title)) return false;
        return allowed.isEmpty() ? !blocked.isEmpty() : matches(allowed, title);
    }

    public boolean hasInteractionCandidates() {
        return !allowed.isEmpty() || !blocked.isEmpty();
    }

    public boolean hasFullscreenExceptions() {
        return !fullscreen.isEmpty();
    }

    public boolean keepsMascotsVisible(String title) {
        return matches(fullscreen, title);
    }

    public boolean appearsAboveMascots(String title) {
        return matches(aboveMascots, title);
    }

    public boolean hasAboveMascots() {
        return !aboveMascots.isEmpty();
    }
}
