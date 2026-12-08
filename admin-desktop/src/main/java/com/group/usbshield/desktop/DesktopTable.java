package com.group.usbshield.desktop;

import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.scene.control.*;
import javafx.scene.layout.HBox;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

final class DesktopTable {
    record Row(Object source, List<String> cells, boolean detail) {
        Row(Object source, List<String> cells) { this(source, cells, true); }
    }
    record RowAction(String label, Runnable run) {}

    private DesktopTable() {}

    static <T> void show(TableView<Row> table, List<T> items, List<String> headings, Function<T, List<String>> values,
                         Consumer<Object> openDetails, Function<Object, List<RowAction>> actions) {
        show(table, items, headings, values, openDetails, actions, Map.of());
    }

    static <T> void show(TableView<Row> table, List<T> items, List<String> headings, Function<T, List<String>> values,
                         Consumer<Object> openDetails, Function<Object, List<RowAction>> actions,
                         Map<String, UnaryOperator<String>> tooltipText) {
        showRows(table, items.stream().map(item -> new Row(item, values.apply(item))).toList(),
                headings, openDetails, actions, tooltipText);
    }

    static void showRows(TableView<Row> table, List<Row> rows, List<String> headings, Consumer<Object> openDetails,
                         Function<Object, List<RowAction>> actions, Map<String, UnaryOperator<String>> tooltipText) {
        var columns = new ArrayList<TableColumn<Row, ?>>(headings.size() + 1);
        if (openDetails != null) columns.add(detailColumn(openDetails));
        if (actions != null) columns.add(actionColumn(actions));
        for (int index = 0; index < headings.size(); index++) {
            var heading = headings.get(index);
            columns.add(textColumn(heading, index, tooltipText.getOrDefault(heading, value -> value)));
        }
        table.getColumns().setAll(columns);
        table.getItems().setAll(rows);
        table.setPlaceholder(new Label("Không có kết quả."));
        fitColumns(table);
    }

    static void fitColumns(TableView<Row> table) {
        var minimum = table.getColumns().stream().mapToDouble(TableColumn::getMinWidth).sum();
        var policy = table.getWidth() >= minimum + 20
                ? TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN : TableView.UNCONSTRAINED_RESIZE_POLICY;
        if (table.getColumnResizePolicy() != policy) table.setColumnResizePolicy(policy);
    }

    static Tooltip tooltip(String text) {
        var tooltip = new Tooltip(text);
        tooltip.setShowDelay(Duration.millis(225));
        tooltip.setShowDuration(Duration.seconds(15));
        tooltip.setMaxWidth(440);
        tooltip.setWrapText(true);
        return tooltip;
    }

    private static TableColumn<Row, Row> detailColumn(Consumer<Object> open) {
        var column = new TableColumn<Row, Row>("Chi tiết");
        column.setCellValueFactory(row -> new ReadOnlyObjectWrapper<>(row.getValue()));
        column.setCellFactory(ignored -> new TableCell<>() {
            private final Button button = new Button("Xem chi tiết");
            {
                button.setOnAction(event -> { if (getItem() != null) open.accept(getItem().source()); });
            }
            @Override protected void updateItem(Row value, boolean empty) {
                super.updateItem(value, empty);
                    setGraphic(empty || value == null || !value.detail() ? null : button);
            }
        });
        column.setPrefWidth(114);
        column.setMinWidth(108);
        column.setSortable(false);
        return column;
    }

    private static TableColumn<Row, Row> actionColumn(Function<Object, List<RowAction>> actions) {
        var column = new TableColumn<Row, Row>("Thao tác");
        column.setMinWidth(108);
        column.setPrefWidth(column.getMinWidth());
        column.setSortable(false);
        column.setCellValueFactory(row -> new ReadOnlyObjectWrapper<>(row.getValue()));
        column.setCellFactory(ignored -> new TableCell<>() {
            private final HBox buttons = new HBox(4);
            @Override protected void updateItem(Row row, boolean empty) {
                super.updateItem(row, empty);
                buttons.getChildren().clear();
                if (!empty && row != null) {
                    for (var action : actions.apply(row.source())) {
                        var button = new Button(action.label());
                        button.setOnAction(event -> action.run().run());
                        buttons.getChildren().add(button);
                    }
                }
                setGraphic(buttons.getChildren().isEmpty() ? null : buttons);
            }
        });
        return column;
    }

    private static TableColumn<Row, String> textColumn(String name, int field, UnaryOperator<String> tooltipText) {
        var column = new TableColumn<Row, String>(name);
        column.setMinWidth(85);
        column.setPrefWidth(field == 0 || name.contains("điểm") || name.equals("Lý do") ? 154 : 120);
        double minimum = switch (name) {
                case "Thời điểm", "Thời điểm cấp", "Liên lạc cuối", "Ghi nhận cuối" -> 148;
                case "Quyết định / Kết quả" -> 143;
                case "IP", "Revision" -> 66;
                default -> 85;
        };
        column.setMinWidth(minimum);
        column.setCellValueFactory(row -> new ReadOnlyStringWrapper(row.getValue().cells().get(field)));
        column.setCellFactory(ignored -> new TableCell<>() {
            @Override protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                setText(empty ? null : value);
                setTooltip(empty || value == null || "—".equals(value) ? null
                        : tooltip(tooltipText.apply(value)));
            }
        });
        column.setSortable(false);
        return column;
    }
}
