package me.sajit.javacompiler.worker;

import com.sun.jdi.*;

import java.util.*;

/**
 * Writes a value of the program being debugged as text. It only reads fields and never calls a method such as toString,
 * which could change the program or never return. So the collections people use most are read from the inside.
 */
final class ValueWriter {
    private static final int MAX_LENGTH = 400;
    private static final int MAX_ITEMS = 50;
    private static final int MAX_NESTING = 30;
    private static final int MAX_BUCKETS = 20_000;
    private static final int MAX_STRING_BYTES = 100_000; // Longer ones are not worth copying over.
    private static final Set<String> BOXES = Set.of("java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte",
            "java.lang.Character", "java.lang.Boolean", "java.lang.Double", "java.lang.Float",
            "java.util.concurrent.atomic.AtomicInteger", "java.util.concurrent.atomic.AtomicLong");

    /** Boxes and strings never change, and each costs a trip to the program. The debugger does not reuse ids. */
    private final Map<Long, String> constants = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
            return size() > 5000;
        }
    };
    private final Map<ReferenceType, List<Field>> fields = new HashMap<>();
    private final Deque<Long> open = new ArrayDeque<>();
    private StringBuilder text;

    private static final class Full extends RuntimeException {
        Full() {
            super(null, null, false, false);
        }
    }

    private interface Items {
        /** Writes item {@code i}; false when there are no more. */
        boolean write(int i);
    }

    String write(Value value) {
        text = new StringBuilder();
        open.clear();
        try {
            value(value);
        } catch (Full e) {
            return text.substring(0, MAX_LENGTH) + "\u2026";
        } catch (ObjectCollectedException | ClassCastException | NullPointerException | IndexOutOfBoundsException e) {
            text.append("\u2026?"); // Another thread was changing it, or this JDK keeps it differently.
        }
        return text.toString();
    }

    private void add(String s) {
        text.append(s);
        if (text.length() > MAX_LENGTH) {
            throw new Full();
        }
    }

    private void value(Value value) {
        if (value == null) {
            add("null");
        } else if (value instanceof CharValue c) {
            add("'" + c.value() + "'");
        } else if (value instanceof StringReference s) {
            add(constant(s, () -> string(s)));
        } else if (!(value instanceof ObjectReference object)) {
            add(value.toString());
        } else if (open.contains(object.uniqueID()) || open.size() >= MAX_NESTING) {
            add("\u2026");
        } else {
            open.push(object.uniqueID());
            object(object);
            open.pop();
        }
    }

    private String constant(ObjectReference object, java.util.function.Supplier<String> read) {
        String known = constants.get(object.uniqueID());
        if (known == null) {
            known = read.get();
            constants.put(object.uniqueID(), known);
        }
        return known;
    }

    private static String string(StringReference s) {
        ArrayReference bytes = (ArrayReference) get(s, "value");
        if (bytes.length() > MAX_STRING_BYTES) {
            return "<a long string>";
        }
        String value = s.value();
        String shown = value.length() > MAX_LENGTH ? value.substring(0, MAX_LENGTH) + "\u2026" : value;
        return '"' + shown.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\r") + '"';
    }

    private static List<Value> start(ArrayReference array) {
        return array.length() == 0 ? List.of() : array.getValues(0, Math.min(array.length(), 4 * MAX_ITEMS));
    }

    private static Value get(ObjectReference object, String field) {
        return object.getValue(object.referenceType().fieldByName(field));
    }

    private static int number(ObjectReference object, String field) {
        return ((PrimitiveValue) get(object, field)).intValue();
    }

    private void object(ObjectReference object) {
        String type = object.referenceType().name();
        if (object instanceof ArrayReference array) {
            int length = array.length();
            List<Value> values = length == 0 ? List.of() : array.getValues(0, Math.min(length, MAX_ITEMS));
            list("[", values, length, "]");
        } else if (BOXES.contains(type)) {
            // Not the atomic ones: those change.
            add(type.contains("atomic") ? get(object, "value").toString() : constant(object, () -> {
                Value v = get(object, "value");
                return v instanceof CharValue c ? "'" + c.value() + "'" : v.toString();
            }));
        } else if (!type.startsWith("java.")) {
            fields(object);
        } else {
            library(object, type);
        }
    }

    private void library(ObjectReference object, String type) {
        switch (type) {
            case "java.util.ArrayList" -> array((ArrayReference) get(object, "elementData"), 0, number(object, "size"));
            case "java.util.Vector", "java.util.Stack" -> array((ArrayReference) get(object, "elementData"), 0, number(object, "elementCount"));
            case "java.util.PriorityQueue" -> array((ArrayReference) get(object, "queue"), 0, number(object, "size"));
            case "java.util.Arrays$ArrayList" -> value(get(object, "a"));
            case "java.util.ArrayDeque" -> {
                ArrayReference elements = (ArrayReference) get(object, "elements");
                int head = number(object, "head");
                int size = Math.floorMod(number(object, "tail") - head, elements.length());
                array(elements, head, size);
            }
            case "java.util.LinkedList" -> {
                ObjectReference[] node = {(ObjectReference) get(object, "first")};
                items("[", "]", i -> {
                    if (node[0] == null) {
                        return false;
                    }
                    separate(i);
                    value(get(node[0], "item"));
                    node[0] = (ObjectReference) get(node[0], "next");
                    return true;
                });
            }
            case "java.util.ImmutableCollections$ListN", "java.util.ImmutableCollections$SetN" -> {
                List<Value> values = start((ArrayReference) get(object, "elements")).stream().filter(Objects::nonNull).toList();
                boolean list = type.endsWith("ListN");
                list(list ? "[" : "{", values, list ? ((ArrayReference) get(object, "elements")).length() : number(object, "size"), list ? "]" : "}");
            }
            case "java.util.ImmutableCollections$List12", "java.util.ImmutableCollections$Set12" -> {
                boolean list = type.endsWith("List12");
                add(list ? "[" : "{");
                value(get(object, "e0"));
                // The second one is a marker object when there is none.
                if (get(object, "e1") instanceof ObjectReference second && !second.referenceType().name().equals("java.lang.Object")) {
                    add(", ");
                    value(second);
                }
                add(list ? "]" : "}");
            }
            case "java.util.ImmutableCollections$Map1" -> {
                add("{");
                entry(get(object, "k0"), get(object, "v0"));
                add("}");
            }
            case "java.util.ImmutableCollections$MapN" -> {
                List<Value> table = start((ArrayReference) get(object, "table"));
                boolean first = true;
                add("{");
                for (int i = 0; i < table.size(); i += 2) {
                    if (table.get(i) != null) {
                        add(first ? "" : ", ");
                        entry(table.get(i), table.get(i + 1));
                        first = false;
                    }
                }
                add("}");
            }
            case "java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap", "java.util.concurrent.ConcurrentHashMap" -> map(object, true);
            case "java.util.HashSet", "java.util.LinkedHashSet" -> map((ObjectReference) get(object, "map"), false);
            case "java.util.TreeSet" -> map((ObjectReference) get(object, "m"), false);
            case "java.util.HashMap$Node", "java.util.LinkedHashMap$Entry", "java.util.HashMap$TreeNode", "java.util.TreeMap$Entry",
                 "java.util.AbstractMap$SimpleEntry", "java.util.KeyValueHolder" -> {
                value(get(object, "key"));
                add("=");
                value(get(object, "value"));
            }
            case "java.lang.StringBuilder", "java.lang.StringBuffer" -> {
                int count = number(object, "count");
                boolean wide = number(object, "coder") == 1;
                ArrayReference bytes = (ArrayReference) get(object, "value");
                int shown = Math.min(count, MAX_LENGTH);
                StringBuilder s = new StringBuilder();
                List<Value> raw = shown == 0 ? List.of() : bytes.getValues(0, wide ? shown * 2 : shown);
                for (int i = 0; i < shown; i++) {
                    int c = ((ByteValue) raw.get(wide ? 2 * i : i)).value() & 0xff;
                    s.append((char) (wide ? c | (((ByteValue) raw.get(2 * i + 1)).value() & 0xff) << 8 : c)); // Little-endian machines only.
                }
                add('"' + s.toString().replace("\n", "\\n") + '"');
            }
            case "java.util.Optional" -> {
                add("Optional(");
                value(get(object, "value"));
                add(")");
            }
            case "java.lang.Class" -> add(((ClassObjectReference) object).reflectedType().name() + ".class");
            case "java.util.EnumMap", "java.util.BitSet", "java.util.Scanner" -> add("<" + shortName(type) + ">");
            default -> {
                Field message = object.referenceType().fieldByName("detailMessage"); // of an exception
                if (message != null) {
                    add(shortName(type) + "(");
                    value(object.getValue(message));
                    add(")");
                } else {
                    add("<" + shortName(type) + ">");
                }
            }
        }
    }

    /** Of a class of the program, or something generated for it. */
    private void fields(ObjectReference object) {
        ReferenceType type = object.referenceType();
        String name = shortName(type.name());
        if (type.name().contains("$$Lambda")) {
            add("<lambda>");
            return;
        }
        if (type instanceof ClassType c && (c.isEnum() || c.superclass() != null && c.superclass().isEnum())) {
            add(((StringReference) get(object, "name")).value());
            return;
        }
        List<Field> own = fields.computeIfAbsent(type, t -> t.allFields().stream().filter(f -> !f.isStatic() && !f.isSynthetic()
                && (!f.declaringType().name().startsWith("java.") || f.name().equals("detailMessage"))).toList());
        Map<Field, Value> all = object.getValues(own);
        items(name + "{", "}", i -> {
            if (i >= own.size()) {
                return false;
            }
            separate(i);
            Field f = own.get(i);
            add((f.name().equals("detailMessage") ? "message" : f.name()) + "=");
            value(all.get(f));
            return true;
        });
    }

    private static String shortName(String type) {
        return type.substring(type.lastIndexOf('.') + 1).replaceFirst("^.*\\$(?=[A-Za-z])", "");
    }

    private void separate(int i) {
        if (i > 0) {
            add(", ");
        }
    }

    private void items(String start, String end, Items items) {
        add(start);
        for (int i = 0; ; i++) {
            if (i == MAX_ITEMS) {
                add(", \u2026");
                break;
            }
            if (!items.write(i)) {
                break;
            }
        }
        add(end);
    }

    private void list(String start, List<Value> values, int size, String end) {
        add(start);
        for (int i = 0; i < Math.min(values.size(), MAX_ITEMS); i++) {
            separate(i);
            value(values.get(i));
        }
        if (size > MAX_ITEMS) {
            add(", \u2026 " + (size - MAX_ITEMS) + " more");
        }
        add(end);
    }

    /** {@code size} elements from {@code from} on, going around at the end. */
    private void array(ArrayReference elements, int from, int size) {
        List<Value> values = new ArrayList<>();
        int wanted = Math.min(size, MAX_ITEMS);
        int first = Math.min(wanted, elements.length() - from);
        if (first > 0) {
            values.addAll(elements.getValues(from, first));
        }
        if (wanted > first) {
            values.addAll(elements.getValues(0, wanted - first));
        }
        list("[", values, size, "]");
    }

    private void entry(Value key, Value value) {
        value(key);
        add("=");
        value(value);
    }

    private void map(ObjectReference map, boolean withValues) {
        Iterator<ObjectReference> nodes = nodes(map);
        items("{", "}", i -> {
            if (!nodes.hasNext()) {
                return false;
            }
            separate(i);
            ObjectReference node = nodes.next();
            boolean concurrent = node.referenceType().fieldByName("value") == null;
            value(get(node, "key"));
            if (withValues) {
                add("=");
                value(get(node, concurrent ? "val" : "value"));
            }
            return true;
        });
    }

    /** The entries in the order that iterating over the map gives. */
    private static Iterator<ObjectReference> nodes(ObjectReference map) {
        ReferenceType type = map.referenceType();
        List<ObjectReference> found = new ArrayList<>();
        if (type.fieldByName("root") != null) { // TreeMap
            Deque<ObjectReference> path = new ArrayDeque<>();
            ObjectReference node = (ObjectReference) get(map, "root");
            while ((node != null || !path.isEmpty()) && found.size() <= MAX_ITEMS) {
                for (; node != null; node = (ObjectReference) get(node, "left")) {
                    path.push(node);
                }
                node = path.pop();
                found.add(node);
                node = (ObjectReference) get(node, "right");
            }
        } else if (type.fieldByName("head") != null) { // LinkedHashMap
            for (ObjectReference n = (ObjectReference) get(map, "head"); n != null && found.size() <= MAX_ITEMS; n = (ObjectReference) get(n, "after")) {
                found.add(n);
            }
        } else if (get(map, "table") instanceof ArrayReference table) {
            for (Value bucket : table.length() == 0 ? List.<Value>of() : table.getValues(0, Math.min(table.length(), MAX_BUCKETS))) {
                for (ObjectReference n = (ObjectReference) bucket; n != null && found.size() <= MAX_ITEMS; n = (ObjectReference) get(n, "next")) {
                    found.add(n);
                }
            }
        }
        return found.iterator();
    }
}
