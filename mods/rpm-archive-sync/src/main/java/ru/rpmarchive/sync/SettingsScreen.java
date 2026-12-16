package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Style;

import org.lwjgl.glfw.GLFW;

import java.util.*;

final class SettingsScreen extends ArchiveScreen {
    private final ArchiveConfig initial = ArchiveSyncClient.settings();
    private final List<String> servers = new ArrayList<>(initial.servers());
    private boolean enabled = initial.enabled();
    private String token = "";
    private final int[] keys = {
        initial.menuKey(),
        initial.ui().cacheKey(),
        initial.ui().settingsKey(),
        initial.ui().detailKey(),
        initial.ui().nbtKey() == initial.menuKey() ? -1 : initial.ui().nbtKey()
    };
    private int delay = initial.ui().deliveryDelay();
    private int binding = -1;
    private int section;
    private int serverIndex;
    private String address = servers.isEmpty() ? "" : servers.get(0);
    private String theme = initial.ui().theme();
    private String hex = "%06X".formatted(initial.ui().accent());
    private int scale = initial.ui().scale(),
            size = initial.ui().cards(),
            animation = initial.ui().animation();
    private boolean effects = initial.ui().effects(),
            borders = initial.ui().borders(),
            grid = initial.ui().grid();
    private boolean saving;

    @Override
    UiPreferences ui() {
        if (theme == null) return ArchiveSyncClient.settings().ui();
        int color =
                hex != null && hex.matches("#?[0-9a-fA-F]{6}")
                        ? Integer.parseInt(hex.replace("#", ""), 16)
                        : initial.ui().accent();
        return new UiPreferences(
                theme, color, scale, size, animation, effects, borders, grid, keys[1], keys[2],
                keys[3], keys[4], delay);
    }

    SettingsScreen(Screen parent) {
        super(parent, "RPM / ARCHIVE · Настройки");
    }

    @Override
    protected void init() {
        int w = Math.min(width - 20, 420), x = (width - w) / 2, tab = w / 4;
        for (int i = 0; i < 4; i++) {
            int index = i;
            nav(
                    List.of("Сбор и API", "Серверы", "Интерфейс", "Клавиши").get(i),
                    x + tab * i,
                    32,
                    tab - 2,
                    section == i,
                    () -> {
                        section = index;
                        binding = -1;
                        clearAndInit();
                    });
        }
        if (section == 0) {
            button(
                    enabled ? "Сбор включён" : "Сбор выключен",
                    x,
                    60,
                    w,
                    () -> {
                        enabled = !enabled;
                        clearAndInit();
                    });
            var field =
                    field(
                            ArchiveSyncClient.uploadToken().isEmpty()
                                    ? "Токен RPM_ARCHIVE_TOKEN"
                                    : "Новый токен (необязательно)",
                            token,
                            x,
                            89,
                            w,
                            256,
                            value -> token = value);
            field.setRenderTextProvider(
                    (value, start) ->
                            OrderedText.styledForwardsVisitedString(
                                    "•".repeat(value.length()), Style.EMPTY));
        }
        if (section == 0) {
            button(
                    "RPM Delivery   /   Интервал " + delay + " с",
                    x,
                    138,
                    w,
                    () -> {
                        delay = step(delay, 2, 15, 1);
                        clearAndInit();
                    });
        }
        if (section == 1) {
            button("‹", x, 58, 30, () -> move(-1));
            button("›", x + w - 30, 58, 30, () -> move(1));
            field("Адрес или IP:порт", address, x, 83, w, 300, value -> address = value);
            int third = w / 3;
            button("Добавить", x, 109, third - 2, () -> changeServer(true));
            button("Изменить", x + third, 109, third - 2, () -> changeServer(false)).active =
                    !servers.isEmpty();
            button(
                                    "Удалить",
                                    x + 2 * third,
                                    109,
                                    third - 2,
                                    () -> {
                                        servers.remove(serverIndex);
                                        move(0);
                                    })
                            .active =
                    !servers.isEmpty();
        }
        if (section == 2) {
            button(
                    theme,
                    x,
                    58,
                    w / 2 - 2,
                    () -> {
                        theme = cycle(UiPreferences.THEMES, theme);
                        clearAndInit();
                    });
            field("HEX акцента", hex, x + w / 2, 58, w / 2, 7, value -> hex = value);
            button(
                    "Интерфейс " + scale + "%",
                    x,
                    82,
                    w / 2 - 2,
                    () -> {
                        scale = step(scale, 80, 130, 10);
                        clearAndInit();
                    });
            button(
                    "Карточки " + size + "%",
                    x + w / 2,
                    82,
                    w / 2,
                    () -> {
                        size = step(size, 75, 150, 25);
                        clearAndInit();
                    });
            button(
                    "Переход " + animation + " мс",
                    x,
                    106,
                    w / 2 - 2,
                    () -> {
                        animation = step(animation, 0, 350, 50);
                        clearAndInit();
                    });
            button(
                    effects ? "Эффекты вкл." : "Эффекты выкл.",
                    x + w / 2,
                    106,
                    w / 2,
                    () -> {
                        effects = !effects;
                        clearAndInit();
                    });
            button(
                    borders ? "Цветные рамки" : "Обычные рамки",
                    x,
                    130,
                    w / 2 - 2,
                    () -> {
                        borders = !borders;
                        clearAndInit();
                    });
            button(
                    grid ? "Плитки" : "Список",
                    x + w / 2,
                    130,
                    w / 2,
                    () -> {
                        grid = !grid;
                        clearAndInit();
                    });
        }
        if (section == 3) {
            var labels =
                    List.of(
                            "Главная",
                            "Кэш",
                            "Настройки",
                            "Карточка под курсором",
                            "Полный NBT предмета");
            for (int i = 0; i < keys.length; i++) {
                int index = i;
                button(
                        binding == i
                                ? "Нажмите клавишу · Esc отмена"
                                : labels.get(i) + " · " + keyName(keys[i]),
                        x,
                        55 + i * 21,
                        w,
                        () -> {
                            binding = index;
                            clearAndInit();
                        });
            }
        }
        button("Сохранить", x, height - 38, w / 2 - 2, this::save).active = !saving;
        button("Отмена", x + w / 2, height - 38, w / 2, this::close);
    }

    private void move(int direction) {
        serverIndex =
                servers.isEmpty() ? 0 : Math.floorMod(serverIndex + direction, servers.size());
        address = servers.isEmpty() ? "" : servers.get(serverIndex);
        clearAndInit();
    }

    private void changeServer(boolean add) {
        String host = ArchiveConfig.normalizeServer(address);
        if (host == null) {
            notice = "Введите корректный адрес";
            return;
        }
        if (servers.contains(host) && (add || !servers.get(serverIndex).equals(host))) {
            notice = "Адрес уже в списке";
            return;
        }
        if (add) {
            if (servers.size() == 16) {
                notice = "Максимум 16 адресов";
                return;
            }
            servers.add(host);
            serverIndex = servers.size() - 1;
        } else servers.set(serverIndex, host);
        notice = "";
        move(0);
    }

    boolean capturingKey() {
        return binding >= 0;
    }

    void chooseKey(int key) {
        if (binding < 0) return;
        if (key != GLFW.GLFW_KEY_ESCAPE) {
            if (key == GLFW.GLFW_KEY_BACKSPACE && binding != 0) keys[binding] = -1;
            else if (ArchiveShortcut.bindable(key)) {
                for (int i = 0; i < keys.length; i++)
                    if (i != binding && keys[i] == key) {
                        notice = "Клавиша уже используется в RPM Archive Sync";
                        return;
                    }
                keys[binding] = key;
            } else return;
        }
        binding = -1;
        notice = "";
        clearAndInit();
    }

    private void save() {
        try {
            if (!hex.matches("#?[a-fA-F0-9]{6}"))
                throw new IllegalArgumentException("Укажите HEX из шести цифр");
            var prefs =
                    new UiPreferences(
                            theme,
                            Integer.parseInt(hex.replace("#", ""), 16),
                            scale,
                            size,
                            animation,
                            effects,
                            borders,
                            grid,
                            keys[1],
                            keys[2],
                            keys[3],
                            keys[4],
                            delay);
            var next =
                    new ArchiveConfig(
                            enabled,
                            servers,
                            initial.endpoint(),
                            token.isEmpty() ? initial.token() : token.strip(),
                            keys[0],
                            prefs);
            saving =
                    ArchiveSyncClient.save(
                            next,
                            error -> {
                                saving = false;
                                if (error.isEmpty()) {
                                    if (client.currentScreen == this) close();
                                } else {
                                    notice = error;
                                    if (client.currentScreen == this) clearAndInit();
                                }
                            });
            notice = saving ? "Сохранение…" : "Хранилище ещё загружается";
            clearAndInit();
        } catch (IllegalArgumentException e) {
            notice = e.getMessage();
        }
    }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        paint(ctx);
        title(ctx);
        if (section == 1)
            ctx.drawCenteredTextWithShadow(
                    textRenderer,
                    servers.isEmpty()
                            ? "Список пуст"
                            : (serverIndex + 1)
                                    + " / "
                                    + servers.size()
                                    + " · "
                                    + textRenderer.trimToWidth(
                                            servers.get(serverIndex), width - 130),
                    width / 2,
                    63,
                    foreground());
        if (section == 0)
            line(
                    ctx,
                    "Токен используется при ручной отправке в официальный API RPM.",
                    10,
                    118,
                    width - 20,
                    muted());
        if (section == 3)
            line(ctx, "Backspace снимает дополнительное назначение.", 10, 163, width - 20, muted());
        super.render(ctx, mx, my, delta);
        feedback(ctx);
    }

    private static int step(int value, int min, int max, int amount) {
        return value + amount > max ? min : value + amount;
    }

    private static <T> T cycle(List<T> all, T value) {
        return all.get((all.indexOf(value) + 1) % all.size());
    }

    private static String keyName(int key) {
        if (key == GLFW.GLFW_KEY_COMMA) return "Б / ,";
        return key < 0
                ? "Без клавиши"
                : InputUtil.fromKeyCode(key, 0).getLocalizedText().getString();
    }
}
