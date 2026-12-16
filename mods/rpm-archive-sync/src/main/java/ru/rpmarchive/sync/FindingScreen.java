package ru.rpmarchive.sync;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;

import java.util.ArrayList;

final class FindingScreen extends ArchiveScreen {
    private final Finding row;
    private final ArchiveItem key;
    private final boolean editable;
    private String name, priceText, rarity, collection;
    private boolean priceFocused;
    private int page;
    private net.minecraft.client.gui.widget.TextFieldWidget priceField;

    FindingScreen(Screen parent, Finding row, ArchiveItem item) {
        super(parent, "Характеристики предмета");
        this.row = row;
        key = item;
        editable = row != null;
        assign(item);
    }

    private void assign(ArchiveItem value) {
        name = value.name();
        priceText = value.price() == null ? "" : price(value.price());
        rarity = value.rarity();
        collection = value.collection();
    }

    @Override
    protected void init() {
        int w = Math.min(400, width - 20), x = (width - w) / 2;
        button("Назад", width - 70, 5, 61, this::close);
        button(
                page == 0 ? "Характеристики" : "Данные и варианты",
                x,
                48,
                w,
                () -> {
                    page = 1 - page;
                    clearAndInit();
                });
        priceField = null;
        if (page == 0) {
            var n = field("Название", name, x, 74, w, 100, value -> name = value);
            priceField =
                    field(
                            "Государственная цена",
                            priceText,
                            x,
                            98,
                            w / 2 - 3,
                            22,
                            value -> priceText = value);
            n.setEditable(editable);
            priceField.setEditable(editable);
            button(
                                    rarity.isEmpty() ? "Выбрать редкость" : rarity,
                                    x + w / 2,
                                    98,
                                    w / 2,
                                    () -> {
                                        var all = new ArrayList<String>();
                                        all.add("");
                                        for (var option : Rarity.values()) all.add(option.label);
                                        open(
                                                new ChoiceScreen(
                                                        this,
                                                        "Редкость",
                                                        all,
                                                        value -> rarity = value));
                                    })
                            .active =
                    editable;
            var c =
                    field(
                            "Коллекция",
                            collection,
                            x,
                            122,
                            w / 2 - 3,
                            64,
                            value -> collection = value);
            c.setEditable(editable);
            button(
                                    "Выбрать коллекцию",
                                    x + w / 2,
                                    122,
                                    w / 2,
                                    () -> {
                                        var catalog = ArchiveSyncClient.catalog();
                                        var choices =
                                                new java.util.TreeSet<String>(
                                                        String.CASE_INSENSITIVE_ORDER);
                                        if (catalog != null) choices.addAll(catalog.collections());
                                        for (var found : view().items())
                                            if (!found.item().collection().isEmpty())
                                                choices.add(found.item().collection());
                                        var all = new ArrayList<String>();
                                        all.add("");
                                        all.addAll(choices);
                                        open(
                                                new ChoiceScreen(
                                                        this,
                                                        "Коллекции",
                                                        all,
                                                        value -> collection = value));
                                    })
                            .active =
                    editable;
        } else if (editable) {
            button(
                    "Вернуть исходные данные",
                    x,
                    143,
                    w / 2 - 3,
                    () -> {
                        ArchiveSyncClient.store().edit(row.id(), null, false);
                        close();
                    });
            button("Выбрать вариант", x + w / 2, 143, w / 2, this::chooseVariant).active =
                    row.conflict();
        }
        if (editable) button("Сохранить запись", x, height - 36, w, this::save);
    }

    private void chooseVariant() {
        var variants = new ArrayList<ArchiveItem>();
        variants.add(row.item());
        variants.addAll(row.alternatives());
        var labels = new ArrayList<String>(variants.size());
        for (int i = 0; i < variants.size(); i++) {
            var v = variants.get(i);
            labels.add(
                    (i + 1)
                            + ". "
                            + name(v)
                            + " · "
                            + price(v.price())
                            + " · "
                            + v.rarity()
                            + " · "
                            + v.collection());
        }
        open(
                new ChoiceScreen(
                        this,
                        "Варианты наблюдений",
                        labels,
                        value -> {
                            assign(variants.get(labels.indexOf(value)).fill(row.item()));
                            page = 0;
                        }));
    }

    private void save() {
        try {
            if (ItemText.technical(name)) {
                notice = "Укажите настоящее название или оставьте поле пустым";
                return;
            }
            String digits = priceText.strip();
            Long price = null;
            if (!digits.isEmpty()) {
                if (!digits.matches("(?:[0-9]+|[0-9]{1,3}(?:[. \\u00A0\\u202F][0-9]{3})+)\\$?"))
                    throw new IllegalArgumentException();
                price = Long.valueOf(digits.replaceAll("[^0-9]", ""));
            }
            var next =
                    new ArchiveItem(
                            key.material(),
                            key.customModelData(),
                            name.strip(),
                            price,
                            rarity,
                            collection.strip());
            if (!next.valid()) throw new IllegalArgumentException();
            ArchiveSyncClient.store().edit(row.id(), next, true);
            close();
        } catch (IllegalArgumentException ex) {
            notice = "Проверьте название, цену и коллекцию. Цена от 0 до 1.000.000.000.000$.";
        }
    }

    @Override
    public void tick() {
        boolean focused = priceField != null && priceField.isFocused();
        if (priceField != null && priceFocused && !focused && priceText.matches("[0-9]+")) {
            try {
                priceField.setText(price(Long.parseLong(priceText)));
            } catch (NumberFormatException ignored) {
            }
        }
        priceFocused = focused;
    }

    @Override
    public void render(DrawContext ctx, int mx, int my, float delta) {
        paint(ctx);
        title(ctx);
        ctx.drawItem(preview(key), 10, 29);
        line(
                ctx,
                key.material() + " · CustomModelData " + key.customModelData(),
                34,
                34,
                width - 44,
                muted());
        if (page == 1 && row != null) {
            line(ctx, "Сервер: " + row.server(), 12, 74, width - 24, foreground());
            line(ctx, "Первое обнаружение: " + time(row.first()), 12, 89, width - 24, foreground());
            line(
                    ctx,
                    "Последнее: " + time(row.last()) + " · раз: " + row.count(),
                    12,
                    104,
                    width - 24,
                    foreground());
            line(
                    ctx,
                    status(row).text
                            + (row.hasStandardPrice() ? " · стандартная цена" : "")
                            + (row.inferred() ? " · редкость по цвету" : "")
                            + (row.conflict()
                                    ? " · вариантов: " + (row.alternatives().size() + 1)
                                    : ""),
                    12,
                    119,
                    width - 24,
                    muted());
        }
        super.render(ctx, mx, my, delta);
        feedback(ctx);
    }

    static ItemStack preview(ArchiveItem item) {
        ItemStack stack =
                new ItemStack(Registries.ITEM.get(new Identifier("minecraft", item.material())));
        NbtCompound data = stack.getOrCreateNbt();
        data.putInt("CustomModelData", item.customModelData());
        return stack;
    }
}
