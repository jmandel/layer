package dev.mandel.layer.helm.server;

import android.annotation.SuppressLint;
import android.content.AttributionSource;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/**
 * Structured Android ContentProvider bridge executed under HelmServer's shell identity.
 * Supports query, insert, update and delete with typed values and bound SQL arguments,
 * eliminating fragile shell/SQL quoting and text-row parsing.
 */
@SuppressLint({"PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi"})
final class ContentBridge {
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 1000;
    private static final int MAX_BYTES = 512 * 1024;

    private ContentBridge() {}

    static String run(AttributionSource source, String op, String requestJson) {
        try {
            JSONObject req = new JSONObject(requestJson == null || requestJson.isEmpty() ? "{}" : requestJson);
            String uriStr = req.optString("uri", "").trim();
            if (!uriStr.startsWith("content://")) return "error: uri must start with content://";
            Uri uri = Uri.parse(uriStr);
            String authority = uri.getAuthority();
            if (authority == null || authority.isEmpty()) return "error: uri is missing an authority";
            if (HelmServer.AUTHORITY.equals(authority)) return "error: access to Helm's diagnostic provider is not allowed";

            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            IBinder token = new Binder();
            Object holder = am.getClass()
                    .getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                    .invoke(am, authority, 0, token, "helm-content");
            if (holder == null) return "error: no content provider for " + authority;
            try {
                Object provider = holder.getClass().getField("provider").get(holder);
                if (provider == null) return "error: content provider unavailable for " + authority;
                return switch (op) {
                    case "query" -> doQuery(provider, source, uri, req);
                    case "insert" -> doInsert(provider, source, uri, req);
                    case "update" -> doUpdate(provider, source, uri, req);
                    case "delete" -> doDelete(provider, source, uri, req);
                    default -> "error: unknown content op " + op;
                };
            } finally {
                try {
                    am.getClass()
                            .getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                            .invoke(am, authority, token, 0);
                } catch (Exception ignored) {}
            }
        } catch (InvocationTargetException e) {
            Throwable cause = e.getTargetException() != null ? e.getTargetException() : e;
            return "error: " + (cause.getMessage() != null ? cause.getMessage() : cause.toString());
        } catch (Exception e) {
            return "error: " + (e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static String doQuery(Object provider, AttributionSource source, Uri uri, JSONObject req) throws Exception {
        String[] projection = parseStringArray(req.optJSONArray("projection"));
        Bundle queryArgs = selectionBundle(req);
        String sort = optNullableString(req, "sort");
        if (sort != null) queryArgs.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sort);
        int limit = req.has("limit") ? Math.max(1, Math.min(MAX_LIMIT, req.getInt("limit"))) : DEFAULT_LIMIT;

        Method m = findMethod(provider.getClass(), "query", AttributionSource.class, Uri.class, String[].class, Bundle.class);
        Cursor cursor = (Cursor) m.invoke(provider, source, uri, projection, queryArgs, null);
        if (cursor == null) {
            return new JSONObject().put("rows", new JSONArray()).toString();
        }
        try {
            return encodeCursor(cursor, limit, MAX_BYTES);
        } finally {
            cursor.close();
        }
    }

    private static String doInsert(Object provider, AttributionSource source, Uri uri, JSONObject req) throws Exception {
        JSONObject valuesObj = req.optJSONObject("values");
        if (valuesObj == null) return "error: content.insert requires a values object";
        ContentValues cv = toContentValues(valuesObj);
        Method m = provider.getClass().getMethod("insert", AttributionSource.class, Uri.class, ContentValues.class, Bundle.class);
        Uri inserted = (Uri) m.invoke(provider, source, uri, cv, null);
        if (inserted == null) return "error: insert returned null";
        JSONObject out = new JSONObject().put("uri", inserted.toString());
        String last = inserted.getLastPathSegment();
        if (last != null && !last.isEmpty()) out.put("id", last);
        return out.toString();
    }

    private static String doUpdate(Object provider, AttributionSource source, Uri uri, JSONObject req) throws Exception {
        JSONObject valuesObj = req.optJSONObject("values");
        if (valuesObj == null) return "error: content.update requires a values object";
        ContentValues cv = toContentValues(valuesObj);
        Bundle extras = selectionBundle(req);
        Method m = provider.getClass().getMethod("update", AttributionSource.class, Uri.class, ContentValues.class, Bundle.class);
        int count = (Integer) m.invoke(provider, source, uri, cv, extras);
        return new JSONObject().put("updated", count).toString();
    }

    private static String doDelete(Object provider, AttributionSource source, Uri uri, JSONObject req) throws Exception {
        Bundle extras = selectionBundle(req);
        Method m = provider.getClass().getMethod("delete", AttributionSource.class, Uri.class, Bundle.class);
        int count = (Integer) m.invoke(provider, source, uri, extras);
        return new JSONObject().put("deleted", count).toString();
    }

    private static Method findMethod(Class<?> cls, String name, Class<?> p0, Class<?> p1, Class<?> p2, Class<?> p3) throws NoSuchMethodException {
        for (Method m : cls.getMethods()) {
            Class<?>[] params = m.getParameterTypes();
            if (m.getName().equals(name) && params.length == 5
                    && params[0].equals(p0) && params[1].equals(p1) && params[2].equals(p2) && params[3].equals(p3)) {
                return m;
            }
        }
        throw new NoSuchMethodException(cls.getName() + "." + name);
    }

    static Bundle selectionBundle(JSONObject req) throws Exception {
        Bundle b = new Bundle();
        String where = optNullableString(req, "where");
        if (where != null) b.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where);
        String[] args = parseStringArray(req.optJSONArray("args"));
        if (args != null) b.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args);
        return b;
    }

    static ContentValues toContentValues(JSONObject obj) throws Exception {
        ContentValues cv = new ContentValues();
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object v = obj.get(key);
            if (v == null || v == JSONObject.NULL) {
                cv.putNull(key);
            } else if (v instanceof Boolean) {
                cv.put(key, (Boolean) v);
            } else if (v instanceof Integer) {
                cv.put(key, (Integer) v);
            } else if (v instanceof Long) {
                cv.put(key, (Long) v);
            } else if (v instanceof Number) {
                double d = ((Number) v).doubleValue();
                if (!Double.isFinite(d)) throw new IllegalArgumentException("Non-finite number for " + key);
                if (d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) cv.put(key, (long) d);
                else cv.put(key, d);
            } else if (v instanceof String) {
                cv.put(key, (String) v);
            } else {
                throw new IllegalArgumentException("Unsupported ContentValues type for " + key);
            }
        }
        return cv;
    }

    static String encodeCursor(Cursor cursor, int limit, int maxBytes) throws Exception {
        JSONArray rows = new JSONArray();
        String[] cols = cursor.getColumnNames();
        int totalBytes = 16;
        boolean truncated = false;
        while (cursor.moveToNext()) {
            if (rows.length() >= limit) {
                truncated = true;
                break;
            }
            JSONObject row = new JSONObject();
            for (int i = 0; i < cols.length; i++) {
                String col = cols[i];
                switch (cursor.getType(i)) {
                    case Cursor.FIELD_TYPE_NULL -> row.put(col, JSONObject.NULL);
                    case Cursor.FIELD_TYPE_INTEGER -> row.put(col, cursor.getLong(i));
                    case Cursor.FIELD_TYPE_FLOAT -> row.put(col, cursor.getDouble(i));
                    case Cursor.FIELD_TYPE_STRING -> row.put(col, cursor.getString(i));
                    case Cursor.FIELD_TYPE_BLOB -> {
                        byte[] blob = cursor.getBlob(i);
                        row.put(col, "<blob " + (blob == null ? 0 : blob.length) + " bytes>");
                    }
                    default -> row.put(col, cursor.getString(i));
                }
            }
            int rowBytes = row.toString().getBytes(StandardCharsets.UTF_8).length + 1;
            if (rows.length() > 0 && totalBytes + rowBytes > maxBytes) {
                truncated = true;
                break;
            }
            totalBytes += rowBytes;
            rows.put(row);
        }
        JSONObject out = new JSONObject().put("rows", rows);
        if (truncated) {
            out.put("note", "Showing first " + rows.length() + " rows (more available; narrow where/projection or raise limit up to " + MAX_LIMIT + ").");
        }
        return out.toString();
    }

    private static String optNullableString(JSONObject obj, String key) {
        if (!obj.has(key) || obj.isNull(key)) return null;
        String s = obj.optString(key, "");
        return s.isEmpty() ? null : s;
    }

    private static String[] parseStringArray(JSONArray arr) throws Exception {
        if (arr == null) return null;
        String[] out = new String[arr.length()];
        for (int i = 0; i < arr.length(); i++) {
            Object v = arr.get(i);
            if (v == null || v == JSONObject.NULL) out[i] = "";
            else out[i] = String.valueOf(v);
        }
        return out;
    }
}
