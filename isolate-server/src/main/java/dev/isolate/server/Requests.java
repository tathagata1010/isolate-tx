package dev.isolate.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Typed, validated access to fields of a parsed JSON request. Every failure is a 400. */
final class Requests {
    private Requests() {
    }

    static String string(Map<String, Object> req, String field, String fallback) {
        Object v = req.get(field);
        if (v == null) {
            return fallback;
        }
        if (!(v instanceof String s)) {
            throw ApiError.badRequest("'" + field + "' must be a string");
        }
        return s;
    }

    static long longValue(Map<String, Object> req, String field, long fallback, long min, long max) {
        Object v = req.get(field);
        if (v == null) {
            return fallback;
        }
        long n;
        if (v instanceof Long l) {
            n = l;
        } else if (v instanceof String s) { // accept "1850" too: big numbers travel as strings
            try {
                n = Long.parseLong(s);
            } catch (NumberFormatException e) {
                throw ApiError.badRequest("'" + field + "' must be an integer");
            }
        } else {
            throw ApiError.badRequest("'" + field + "' must be an integer");
        }
        if (n < min || n > max) {
            throw ApiError.badRequest("'" + field + "' must be between " + min + " and " + max);
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Map<String, Object> req, String field) {
        Object v = req.get(field);
        if (!(v instanceof Map)) {
            throw ApiError.badRequest("'" + field + "' must be an object");
        }
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Map<String, Object> req, String field, int maxSize) {
        Object v = req.get(field);
        if (!(v instanceof List)) {
            throw ApiError.badRequest("'" + field + "' must be an array");
        }
        List<Object> list = (List<Object>) v;
        if (list.size() > maxSize) {
            throw ApiError.badRequest("'" + field + "' has more than " + maxSize + " entries");
        }
        return list;
    }

    static List<String> stringList(Map<String, Object> req, String field, int maxSize) {
        List<String> out = new ArrayList<>();
        for (Object o : list(req, field, maxSize)) {
            if (!(o instanceof String s)) {
                throw ApiError.badRequest("'" + field + "' must contain only strings");
            }
            out.add(s);
        }
        return out;
    }
}
