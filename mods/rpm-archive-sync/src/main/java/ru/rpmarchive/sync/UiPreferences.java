package ru.rpmarchive.sync;

import java.util.List;

record UiPreferences(
        String theme,
        int accent,
        int scale,
        int cards,
        int animation,
        boolean effects,
        boolean borders,
        boolean grid,
        int cacheKey,
        int settingsKey,
        int detailKey) {
    static final List<String> THEMES = List.of("Тёмная", "AMOLED", "Светлая");
    static final UiPreferences DEFAULT =
            new UiPreferences(THEMES.get(0), 0xA78BFA, 100, 100, 150, true, true, true, -1, -1, -1);

    UiPreferences {
        if (!THEMES.contains(theme)) theme = THEMES.get(0);
        if (accent < 0 || accent > 0xFFFFFF) accent = 0xA78BFA;
        scale = Math.max(80, Math.min(130, scale));
        cards = Math.max(75, Math.min(150, cards));
        animation = Math.max(0, Math.min(350, animation));
        if (!ArchiveShortcut.bindable(cacheKey)) cacheKey = -1;
        if (!ArchiveShortcut.bindable(settingsKey)) settingsKey = -1;
        if (!ArchiveShortcut.bindable(detailKey)) detailKey = -1;
    }
}
