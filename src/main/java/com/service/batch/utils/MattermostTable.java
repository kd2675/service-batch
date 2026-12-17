package com.service.batch.utils;

import java.net.URI;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** A Markdown table. Plain values are text; only factory-created cells can contain markup. */
public final class MattermostTable {
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private final StringJoiner lines = new StringJoiner("\n");
    private final int width;

    public static final class Column {
        private final String title;
        private final String separator;

        private Column(String title, String separator) {
            this.title = title;
            this.separator = separator;
        }

        public static Column left(String title) { return new Column(title, ":---"); }
        public static Column center(String title) { return new Column(title, ":---:"); }
        public static Column right(String title) { return new Column(title, "---:"); }
    }

    public MattermostTable(Column... columns) {
        width = columns.length;
        if (width == 0) throw new IllegalArgumentException("Empty table header");
        var header = new StringJoiner(" | ", "| ", " |");
        var separator = new StringJoiner("|", "|", "|");
        for (var column : columns) {
            header.add(text(column.title));
            separator.add(column.separator);
        }
        lines.add(header.toString()).add(separator.toString());
    }

    public void row(Object... cells) {
        if (cells.length != width) throw new IllegalArgumentException("Expected " + width + " cells, got " + cells.length);
        var line = new StringJoiner(" | ", "| ", " |");
        for (Object cell : cells) {
            line.add(cell instanceof Cell formatted ? formatted.toString() : text(Objects.toString(cell, "")));
        }
        lines.add(line.toString());
    }

    public String render() {
        return lines.toString();
    }

    public String render(String heading, String footer) {
        // Mattermost consumes the table as ordinary text if it immediately follows a paragraph.
        return String.join("\n\n", heading, render(), footer);
    }

    public static String text(String value) {
        String plain = value == null ? "" : SPACE.matcher(value).replaceAll(" ").strip();
        if (plain.isEmpty()) return "-";
        return plain.replace("|", "｜").replace("@", "＠").replace("[", "［").replace("]", "］")
                .replace("`", "＇").replace("*", "＊").replace("\\", "＼").replace("<", "＜").replace(">", "＞");
    }

    public static final class Cell {
        private final String markdown;

        private Cell(String markdown) {
            this.markdown = markdown;
        }

        @Override
        public String toString() {
            return markdown;
        }
    }

    public static Cell link(String title, String url) {
        String label = text(title);
        String target = destination(url);
        return new Cell(target.isEmpty() ? label : "[" + label + "](" + target + ")");
    }

    public static Cell code(String value) {
        return new Cell("`" + text(value) + "`");
    }

    public static Cell image(String url, int size) {
        String target = destination(url);
        String dimensions = size > 0 ? " =" + size + "x" + size : "";
        return new Cell(target.isEmpty() ? "-" : "![](" + target + dimensions + ")");
    }

    private static String destination(String url) {
        if (url == null || url.isBlank()) return "";
        String target = url.strip().replace("|", "%7C").replace("(", "%28").replace(")", "%29").replace(" ", "%20");
        if (target.startsWith("//")) target = "https:" + target;
        try {
            URI uri = URI.create(target);
            if (uri.getHost() == null || uri.getRawUserInfo() != null
                    || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return "";
            }
            return target;
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }
}
