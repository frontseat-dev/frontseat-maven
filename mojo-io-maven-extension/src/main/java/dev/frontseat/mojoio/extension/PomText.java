package dev.frontseat.mojoio.extension;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A POM as its file says it: its elements, each with where its content stands in the text, so that a place of
 * it can be given another value with every other character, comments and layout among them, kept. It reads
 * what a POM is written in (elements, attributes, comments, CDATA, processing instructions and a document type
 * with no internal subset), in the encoding its declaration says, else UTF-8; what it cannot read it says by
 * name.
 */
final class PomText {

    private static final Pattern ENCODING = Pattern.compile("^<\\?xml[^>]*encoding\\s*=\\s*[\"']([^\"']+)[\"']");

    /** An element: its name, the span of its content (between its tags), and its child elements in order. */
    static final class Element {
        final String name;
        /** Where the element's start tag begins: its {@code <}. */
        final int start;
        final int contentStart;
        int contentEnd;
        /** Just after the element's end tag, or its empty tag. */
        int end;
        final List<Element> children = new ArrayList<>();
        /** The element this one is in; {@code null} for the root. */
        Element parent;
        private final String text;

        private Element(String name, int start, int contentStart, String text) {
            this.name = name;
            this.start = start;
            this.contentStart = contentStart;
            this.contentEnd = contentStart;
            this.text = text;
        }

        /** The child elements called {@code name}, in order. */
        List<Element> all(String name) {
            return children.stream().filter(c -> c.name.equals(name)).toList();
        }

        /** The first child element called {@code name}, or {@code null}. */
        Element child(String name) {
            return children.stream().filter(c -> c.name.equals(name)).findFirst().orElse(null);
        }

        /** The text of the child {@code name}, its entities read and trimmed as Maven reads it; {@code null} where none. */
        String value(String name) {
            Element child = child(name);
            return child == null ? null : child.value();
        }

        /** Whether the element is written as one empty tag ({@code <version/>}). */
        boolean empty() {
            return end == contentStart;
        }

        /** This element's text, its entities and CDATA read and trimmed as Maven reads it. */
        String value() {
            try {
                return decode(text.substring(contentStart, contentEnd)).trim();
            } catch (IllegalArgumentException e) {
                throw new Resolution.Refused("pom-text", "<" + name + "> could not be read: " + e.getMessage() + ".");
            }
        }
    }

    /** A change of the text: what stands from {@code start} to {@code end} becomes {@code with}. */
    record Edit(int start, int end, String with) {}

    final String text;
    final Charset charset;
    final Element project;

    private PomText(String text, Charset charset, Element project) {
        this.text = text;
        this.charset = charset;
        this.project = project;
    }

    /** Reads {@code file}: refused by name where it cannot be read as a POM. */
    static PomText read(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        Charset charset = charset(bytes);
        String text = new String(bytes, charset);
        try {
            return new PomText(text, charset, parse(text));
        } catch (IllegalArgumentException e) {
            throw new Resolution.Refused("pom-text", "the POM " + file + " could not be read for the places its "
                    + "versions are written at: " + e.getMessage() + ".");
        }
    }

    /** The text with {@code edits} made, none of which overlap. */
    String with(List<Edit> edits) {
        StringBuilder out = new StringBuilder(text);
        List<Edit> sorted = new ArrayList<>(edits);
        sorted.sort(Comparator.comparingInt(Edit::start).reversed());
        for (Edit edit : sorted) {
            out.replace(edit.start(), edit.end(), edit.with());
        }
        return out.toString();
    }

    /** Writes the text with {@code edits} made to {@code to}, in the encoding it was read in. */
    void write(List<Edit> edits, Path to) throws IOException {
        Files.write(to, with(edits).getBytes(charset));
    }

    /**
     * The {@code version} element whose start tag is on {@code line} (from 1) nearest {@code column}, as Maven
     * says where it read one ({@code InputLocation}); {@code null} where there is none.
     */
    Element versionAt(int line, int column) {
        if (versions == null) {
            Map<Integer, List<Element>> byLine = new java.util.HashMap<>();
            for (Element each : all(project)) {
                if (each.name.equals("version")) {
                    // Maven says the line its reader is on: of the start tag's "<", or of its ">" where it spans lines.
                    byLine.computeIfAbsent(lineOf(each.start), k -> new ArrayList<>()).add(each);
                    if (lineOf(each.contentStart - 1) != lineOf(each.start)) {
                        byLine.computeIfAbsent(lineOf(each.contentStart - 1), k -> new ArrayList<>()).add(each);
                    }
                }
            }
            versions = byLine;
        }
        Element best = null;
        int distance = Integer.MAX_VALUE;
        for (Element each : versions.getOrDefault(line, List.of())) {
            int from = each.start - lineStart(each.start) + 1;
            int to = each.contentStart - lineStart(each.contentStart) + 1;
            int d = column >= from && column <= to + 1 ? 0 : Math.min(Math.abs(column - from), Math.abs(column - to));
            if (d < distance) {
                distance = d;
                best = each;
            }
        }
        return best;
    }

    /** The version elements, by each line Maven may say one is on. */
    private Map<Integer, List<Element>> versions;

    private static List<Element> all(Element from) {
        List<Element> out = new ArrayList<>();
        out.add(from);
        for (Element child : from.children) {
            out.addAll(all(child));
        }
        return out;
    }

    private int lineOf(int offset) {
        if (lines == null) {
            List<Integer> starts = new ArrayList<>();
            starts.add(0);
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    starts.add(i + 1);
                }
            }
            lines = starts.stream().mapToInt(Integer::intValue).toArray();
        }
        int at = java.util.Arrays.binarySearch(lines, offset);
        return (at >= 0 ? at : -at - 2) + 1;
    }

    private int lineStart(int offset) {
        return text.lastIndexOf('\n', offset - 1) + 1;
    }

    /** Where each line starts, the first at 0. */
    private int[] lines;

    /** The line ending the text is written with. */
    String newline() {
        return text.contains("\r\n") ? "\r\n" : "\n";
    }

    /** The text a value is written as, between tags. */
    static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static Charset charset(byte[] bytes) {
        if (bytes.length >= 2 && ((bytes[0] & 0xff) == 0xfe && (bytes[1] & 0xff) == 0xff
                || (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xfe)) {
            return StandardCharsets.UTF_16;
        }
        int offset = bytes.length >= 3 && (bytes[0] & 0xff) == 0xef && (bytes[1] & 0xff) == 0xbb
                && (bytes[2] & 0xff) == 0xbf ? 3 : 0;
        String head = new String(bytes, offset, Math.min(bytes.length - offset, 200), StandardCharsets.ISO_8859_1);
        Matcher m = ENCODING.matcher(head);
        if (!m.find()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(m.group(1));
        } catch (RuntimeException unknown) {
            throw new Resolution.Refused("pom-text", "a POM says it is written in " + m.group(1)
                    + ", which this Java does not read.");
        }
    }

    /** The root element, with every element beneath it. */
    static Element parse(String text) {
        List<Element> open = new ArrayList<>();
        Element root = null;
        int i = text.startsWith("\uFEFF") ? 1 : 0;
        while (i < text.length()) {
            int lt = text.indexOf('<', i);
            if (lt < 0) {
                break;
            }
            if (text.startsWith("<!--", lt)) {
                i = after(text, lt, "-->");
            } else if (text.startsWith("<![CDATA[", lt)) {
                i = after(text, lt, "]]>");
            } else if (text.startsWith("<?", lt)) {
                i = after(text, lt, "?>");
            } else if (text.startsWith("<!", lt)) {
                int gt = text.indexOf('>', lt);
                if (gt < 0 || text.substring(lt, gt).contains("[")) {
                    throw new IllegalArgumentException("a document type with an internal subset at " + lt);
                }
                i = gt + 1;
            } else if (text.startsWith("</", lt)) {
                int gt = text.indexOf('>', lt);
                if (gt < 0 || open.isEmpty()) {
                    throw new IllegalArgumentException("an end tag with no element at " + lt);
                }
                Element closed = open.remove(open.size() - 1);
                String name = text.substring(lt + 2, gt).trim();
                if (!name.equals(closed.name)) {
                    throw new IllegalArgumentException("</" + name + "> ends <" + closed.name + "> at " + lt);
                }
                closed.contentEnd = lt;
                closed.end = gt + 1;
                i = gt + 1;
            } else {
                int gt = tagEnd(text, lt);
                boolean empty = text.charAt(gt - 1) == '/';
                int nameEnd = lt + 1;
                while (nameEnd < gt && !Character.isWhitespace(text.charAt(nameEnd)) && text.charAt(nameEnd) != '/'
                        && text.charAt(nameEnd) != '>') {
                    nameEnd++;
                }
                Element element = new Element(text.substring(lt + 1, nameEnd), lt, gt + 1, text);
                if (open.isEmpty()) {
                    if (root != null) {
                        throw new IllegalArgumentException("a second root element at " + lt);
                    }
                    root = element;
                } else {
                    element.parent = open.get(open.size() - 1);
                    open.get(open.size() - 1).children.add(element);
                }
                if (empty) {
                    element.end = gt + 1;
                } else {
                    open.add(element);
                }
                i = gt + 1;
            }
        }
        if (root == null || !open.isEmpty()) {
            throw new IllegalArgumentException(root == null ? "no element" : "<" + open.get(open.size() - 1).name
                    + "> is not ended");
        }
        return root;
    }

    private static int after(String text, int from, String end) {
        int at = text.indexOf(end, from);
        if (at < 0) {
            throw new IllegalArgumentException("no " + end + " after " + from);
        }
        return at + end.length();
    }

    /** Where a start tag at {@code lt} ends, reading its attributes' quoted values. */
    private static int tagEnd(String text, int lt) {
        char quote = 0;
        for (int i = lt + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        throw new IllegalArgumentException("a tag not ended at " + lt);
    }

    /** Text between tags as a reader of XML reads it: comments dropped, CDATA kept, entities read. */
    static String decode(String raw) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < raw.length()) {
            if (raw.startsWith("<!--", i)) {
                i = after(raw, i, "-->");
            } else if (raw.startsWith("<![CDATA[", i)) {
                int end = raw.indexOf("]]>", i);
                out.append(raw, i + 9, end);
                i = end + 3;
            } else if (raw.startsWith("<?", i)) {
                i = after(raw, i, "?>");
            } else if (raw.charAt(i) == '&') {
                int semi = raw.indexOf(';', i);
                if (semi < 0) {
                    throw new IllegalArgumentException("an entity not ended");
                }
                String entity = raw.substring(i + 1, semi);
                out.append(switch (entity) {
                    case "amp" -> "&";
                    case "lt" -> "<";
                    case "gt" -> ">";
                    case "quot" -> "\"";
                    case "apos" -> "'";
                    default -> {
                        if (entity.startsWith("#x")) {
                            yield new String(Character.toChars(Integer.parseInt(entity.substring(2), 16)));
                        } else if (entity.startsWith("#")) {
                            yield new String(Character.toChars(Integer.parseInt(entity.substring(1))));
                        }
                        throw new IllegalArgumentException("the entity &" + entity + "; is not one XML defines");
                    }
                });
                i = semi + 1;
            } else {
                out.append(raw.charAt(i++));
            }
        }
        return out.toString();
    }
}
