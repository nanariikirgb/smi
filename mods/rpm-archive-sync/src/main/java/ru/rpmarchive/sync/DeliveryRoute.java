package ru.rpmarchive.sync;

import java.util.*;

/** Only returns a slot for a recognised RPM navigation control. No product actions. */
final class DeliveryRoute {
    record Cell(int scute, String label, String identity) {
        static final Cell EMPTY = new Cell(0, "", "");

        boolean named(int model, String text) {
            return scute == model && label.equalsIgnoreCase(text);
        }

        boolean shop() {
            return scute == 72 && label.startsWith("Магазин ") && label.length() > 8;
        }

        boolean back() {
            return scute == 51
                    && (label.endsWith("Вернуться к магазинам")
                            || label.endsWith("Вернуться к магазинами"));
        }

        boolean previous() {
            return scute == 51
                    && label.matches("(?iu)^[^а-яa-z]*(?:Назад|Предыдущая(?: страница)?)$");
        }
    }

    record Page(String title, List<Cell> cells) {
        Cell at(int index) {
            return cells.get(index);
        }

        boolean list() {
            return title.equals("Магазины") && cells.size() == 54;
        }
    }

    private enum Stage {
        START,
        LIST,
        SHOP,
        REWIND,
        RETURN,
        NEXT_LIST
    }

    private Stage stage = Stage.START;
    private final Set<String> visited = new HashSet<>();
    private final Set<List<Cell>> productPages = new HashSet<>();
    private final Set<List<Cell>> listingPath = new HashSet<>();
    private String shop = "";
    private int actions;
    int pages;
    int shops;
    String status = "Ждём RPMDelivery";
    boolean reading;
    boolean complete;

    int step(Page page) {
        reading = false;
        if (complete || ++actions > 2000) return stop("Достигнут предел переходов");
        if (stage == Stage.START
                && page.title.equalsIgnoreCase("RPMDelivery")
                && page.cells.size() == 9) {
            var entry = page.at(3);
            if (entry.scute == 71 && entry.label.matches("^[^а-яА-Яa-zA-Z]*Оформить доставку$")) {
                stage = Stage.LIST;
                status = "Открываем магазины";
                return 3;
            }
            return stop("Неизвестная кнопка входа");
        }
        if (page.list() && stage != Stage.SHOP && stage != Stage.REWIND) {
            if (stage == Stage.RETURN) {
                shops++;
                listingPath.clear();
            }
            if (!listingPath.add(page.cells)) return stop("Повтор страницы магазинов");
            if (!page.at(53).equals(Cell.EMPTY) && !page.at(53).named(52, "Далее"))
                return stop("Неизвестная правая кнопка");
            int first = -1;
            for (int i = 0; i < 45; i++) {
                Cell cell = page.at(i);
                if (cell.equals(Cell.EMPTY)) continue;
                if (!cell.shop()) return stop("Неизвестный значок в списке");
                if (first < 0 && !visited.contains(cell.label)) first = i;
            }
            if (first >= 0) {
                shop = page.at(first).label;
                visited.add(shop);
                productPages.clear();
                stage = Stage.SHOP;
                status = "Магазин " + (shops + 1);
                return first;
            }
            if (page.at(53).named(52, "Далее")) {
                stage = Stage.NEXT_LIST;
                status = "Следующие магазины";
                return 53;
            }
            complete = true;
            return stop("Обход завершён");
        }
        if ((stage == Stage.SHOP || stage == Stage.REWIND)
                && page.cells.size() == 54
                && page.title.equals(shop)) {
            var left = page.at(45);
            var right = page.at(53);
            if (!left.back() && !left.previous()) return stop("Неизвестная кнопка возврата");
            if (!right.equals(Cell.EMPTY) && !right.named(52, "Далее"))
                return stop("Неизвестная кнопка перехода");
            if (stage == Stage.SHOP) {
                if (!productPages.add(page.cells)) return stop("Страница товаров повторилась");
                pages++;
                reading = true;
                if (right.named(52, "Далее")) {
                    status = "Магазин " + (shops + 1) + " · следующая страница";
                    return 53;
                }
            } else if (!productPages.remove(page.cells))
                return stop("Незнакомая страница при возврате");
            status = "Возврат к магазинам";
            stage = left.back() ? Stage.RETURN : Stage.REWIND;
            return 45;
        }
        return stop("Меню не совпало с ожидаемым");
    }

    private int stop(String message) {
        status = message;
        return -1;
    }
}
