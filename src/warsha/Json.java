package warsha;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.*;

final class Json {
    private final String source;
    private int index;

    private Json(String source) { this.source = source; }

    static Map<?, ?> object(String source) {
        var parser = new Json(source);
        Object value = parser.read(0);
        parser.space();
        if (parser.index != source.length() || !(value instanceof Map<?, ?> map)) throw invalid();
        return map;
    }

    // Recursion handles nested objects and arrays. The depth limit bounds hostile inputs.
    private Object read(int depth) {
        if (depth > 12) throw invalid();
        space();
        if (index >= source.length()) throw invalid();
        return switch (source.charAt(index)) {
            case '"' -> string();
            case '{' -> {
                var map = new LinkedHashMap<String, Object>();
                index++;
                if (!take('}')) {
                    do {
                        space();
                        String key = string();
                        if (!take(':') || map.containsKey(key)) throw invalid();
                        map.put(key, read(depth + 1));
                    } while (take(','));
                    if (!take('}')) throw invalid();
                }
                yield map;
            }
            case '[' -> {
                var list = new ArrayList<>();
                index++;
                if (!take(']')) {
                    do { list.add(read(depth + 1)); } while (take(','));
                    if (!take(']')) throw invalid();
                }
                yield list;
            }
            case 't' -> literal("true", true);
            case 'f' -> literal("false", false);
            case 'n' -> literal("null", null);
            default -> integer();
        };
    }

    private Long integer() {
        int start = index;
        if (source.charAt(index) == '-') index++;
        int digits = index;
        while (index < source.length() && source.charAt(index) >= '0' && source.charAt(index) <= '9') index++;
        if (index == digits || index - digits > 1 && source.charAt(digits) == '0') throw invalid();
        try { return Long.parseLong(source.substring(start, index)); }
        catch (NumberFormatException ex) { throw invalid(); }
    }

    private Object literal(String token, Object value) {
        if (!source.startsWith(token, index)) throw invalid();
        index += token.length();
        return value;
    }

    private String string() {
        if (index >= source.length() || source.charAt(index++) != '"') throw invalid();
        var text = new StringBuilder();
        while (index < source.length()) {
            char c = source.charAt(index++);
            if (c == '"') return text.toString();
            if (c < 32) throw invalid();
            if (c != '\\') {
                text.append(c);
                continue;
            }
            if (index >= source.length()) throw invalid();
            text.append(switch (source.charAt(index++)) {
                case '"', '\\', '/' -> source.charAt(index - 1);
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'u' -> {
                    if (index + 4 > source.length()) throw invalid();
                    try {
                        char decoded = (char) Integer.parseInt(source.substring(index, index + 4), 16);
                        index += 4;
                        yield decoded;
                    } catch (NumberFormatException ex) { throw invalid(); }
                }
                default -> throw invalid();
            });
        }
        throw invalid();
    }

    private boolean take(char expected) {
        space();
        if (index == source.length() || source.charAt(index) != expected) return false;
        index++;
        return true;
    }

    private void space() {
        while (index < source.length() && " \t\r\n".indexOf(source.charAt(index)) >= 0) index++;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid JSON request");
    }

    static String encode(Object value) {
        if (value == null) return "null";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        if (value instanceof Instant instant) return encode(instant.toString());
        if (value instanceof String string) {
            var out = new StringBuilder("\"");
            for (char c : string.toCharArray()) {
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    default -> {
                        if (c < 32 || Character.isSurrogate(c)) out.append(String.format("\\u%04x", (int) c));
                        else out.append(c);
                    }
                }
            }
            return out.append('"').toString();
        }
        if (value instanceof Map<?, ?> map) {
            var joiner = new StringJoiner(",", "{", "}");
            map.forEach((key, item) -> joiner.add(encode(key.toString()) + ":" + encode(item)));
            return joiner.toString();
        }
        if (value instanceof Iterable<?> list) {
            var joiner = new StringJoiner(",", "[", "]");
            for (Object item : list) joiner.add(encode(item));
            return joiner.toString();
        }
        if (value.getClass().isRecord()) {
            var map = new LinkedHashMap<String, Object>();
            for (RecordComponent field : value.getClass().getRecordComponents()) {
                try { map.put(field.getName(), field.getAccessor().invoke(value)); }
                catch (ReflectiveOperationException ex) { throw new IllegalStateException(ex); }
            }
            return encode(map);
        }
        throw new IllegalArgumentException("Unsupported JSON value");
    }
}
