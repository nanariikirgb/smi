package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;

final class DeliveryScreen extends ArchiveScreen {
    DeliveryScreen(Screen parent) {
        super(parent, "RPM Delivery   /   Просмотр магазинов");
    }

    @Override
    protected void init() {
        int w = Math.min(width - 24, 440), x = (width - w) / 2;
        button("Назад", width - 66, 4, 56, this::close);
        button("Настройки", x, height - 64, w / 2 - 2, () -> open(new SettingsScreen(this)));
        button(
                                "Находки обхода",
                                x + w / 2,
                                height - 64,
                                w / 2,
                                () -> open(new DashboardScreen(this, DeliveryRun.models())))
                        .active =
                !DeliveryRun.models().isEmpty();
        button(
                                "Запустить   /rpmdelivery",
                                x,
                                height - 40,
                                w,
                                () -> {
                                    if (!DeliveryRun.start(client))
                                        notice =
                                                "Закройте контейнер и включите сбор на разрешённом"
                                                    + " сервере";
                                })
                        .active =
                DeliveryRun.ready(client);
    }

    @Override
    public void render(DrawContext ctx, int mx, int my, float d) {
        paint(ctx);
        title(ctx);
        int w = Math.min(width - 24, 440), x = (width - w) / 2;
        panel(ctx, x, 34, w, 86, surface());
        line(
                ctx,
                "Интервал между переходами от " + ui().deliveryDelay() + " с",
                x + 9,
                43,
                w - 16,
                accent());
        line(
                ctx,
                "Мод откроет список магазинов и пролистает товары.",
                x + 9,
                59,
                w - 16,
                foreground());
        line(ctx, "Без покупок. Отправка из кэша вручную.", x + 9, 73, w - 16, foreground());
        line(ctx, "Остановить обход — Esc или любая клавиша.", x + 9, 88, w - 16, foreground());
        line(
                ctx,
                "Запускайте, только если разрешено правилами сервера.",
                x + 9,
                103,
                w - 16,
                muted());
        line(ctx, DeliveryRun.result(), x, 130, w, foreground());
        if (!DeliveryRun.ready(client))
            line(ctx, "Нужен разрешённый сервер и активный сбор.", x, 145, w, 0xffad77);
        super.render(ctx, mx, my, d);
        feedback(ctx);
    }
}
