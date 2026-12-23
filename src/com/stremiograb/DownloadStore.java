package com.stremiograb;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Persistent list of downloads (My Downloads). Each item keeps its own partial file,
 * folder, subtitle list and status. Only one item is downloaded at a time; others wait
 * as "queued" or stay "paused".
 */
public final class DownloadStore {
    private static final String PREFS = "stremiograb";
    private static final String KEY_ITEMS = "download_items_v1";

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_DOWNLOADING = "downloading";
    public static final String STATUS_PAUSED = "paused";
    public static final String STATUS_ERROR = "error";
    public static final String STATUS_DONE = "done";

    private DownloadStore() {
    }

    public static class Item {
        public String id;
        public String hash;
        public int idx;
        public String name;
        public long size;
        public String destDir;
        public String subs = "";
        public String status = STATUS_QUEUED;
        public String note = "";
        public long addedAt = 0;
        /** Partial file in another folder, still to be moved to destDir. */
        public String moveFrom = "";
        /** Replace an existing finished file (applies once, when the download starts). */
        public boolean overwrite = false;

        public String safeName() {
            return DownloadService.sanitizeName(name);
        }

        public File partFile() {
            return new File(destDir, safeName() + ".part");
        }

        public File finalFile() {
            return new File(destDir, safeName());
        }

        /** The unfinished file, wherever it currently is. */
        public File savedPart() {
            File part = partFile();
            if (!part.isFile() && !moveFrom.isEmpty()) {
                File old = new File(moveFrom);
                if (old.isFile()) return old;
            }
            return part;
        }

        /** Bytes downloaded so far. */
        public long savedBytes() {
            return savedPart().length();
        }

        public String[] subsArray() {
            if (subs == null || subs.isEmpty()) return null;
            return subs.split("\n");
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("hash", hash);
            o.put("idx", idx);
            o.put("name", name);
            o.put("size", size);
            o.put("destDir", destDir);
            o.put("subs", subs == null ? "" : subs);
            o.put("status", status);
            o.put("note", note == null ? "" : note);
            o.put("addedAt", addedAt);
            o.put("moveFrom", moveFrom);
            o.put("overwrite", overwrite);
            return o;
        }

        static Item fromJson(JSONObject o) {
            Item it = new Item();
            it.id = o.optString("id", UUID.randomUUID().toString());
            it.hash = o.optString("hash", "");
            it.idx = o.optInt("idx", 0);
            it.name = o.optString("name", "download");
            it.size = o.optLong("size", 0);
            it.destDir = o.optString("destDir", "");
            it.subs = o.optString("subs", "");
            it.status = o.optString("status", STATUS_PAUSED);
            it.note = o.optString("note", "");
            it.addedAt = o.optLong("addedAt", 0);
            it.moveFrom = o.optString("moveFrom", "");
            it.overwrite = o.optBoolean("overwrite", false);
            return it;
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Loads the list; migrates the old single-download prefs on first run. */
    public static synchronized List<Item> load(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String raw = p.getString(KEY_ITEMS, null);
        if (raw == null) {
            List<Item> migrated = migrateLegacy(ctx, p);
            save(ctx, migrated);
            return migrated;
        }
        List<Item> items = new ArrayList<Item>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) items.add(Item.fromJson(o));
            }
        } catch (Exception ignored) {
        }
        return items;
    }

    public static synchronized void save(Context ctx, List<Item> items) {
        JSONArray arr = new JSONArray();
        for (Item it : items) {
            try {
                arr.put(it.toJson());
            } catch (Exception ignored) {
            }
        }
        prefs(ctx).edit().putString(KEY_ITEMS, arr.toString()).apply();
    }

    public static synchronized void add(Context ctx, Item item) {
        List<Item> items = load(ctx);
        items.add(item);
        save(ctx, items);
    }

    public static synchronized void updateStatus(Context ctx, String id, String status, String note) {
        if (id == null) return;
        List<Item> items = load(ctx);
        for (Item it : items) {
            if (id.equals(it.id)) {
                it.status = status;
                it.note = note == null ? "" : note;
                save(ctx, items);
                return;
            }
        }
    }

    /** Sets the note on a finished item, unless it was removed or restarted meanwhile. */
    public static synchronized void noteIfDone(Context ctx, String id, String note) {
        Item it = find(ctx, id);
        if (it != null && STATUS_DONE.equals(it.status)) updateStatus(ctx, id, STATUS_DONE, note);
    }

    /** Clears the one-time move and overwrite steps once they are finished. */
    public static synchronized void clearPrep(Context ctx, String id) {
        List<Item> items = load(ctx);
        for (Item it : items) {
            if (it.id.equals(id)) {
                it.moveFrom = "";
                it.overwrite = false;
                save(ctx, items);
                return;
            }
        }
    }

    /**
     * Puts a download that was cut off (Android closed the app) back in the queue. It keeps
     * its place in line, ahead of anything added after it. Only call this when nothing is
     * downloading.
     */
    public static synchronized void requeueInterrupted(Context ctx) {
        List<Item> items = load(ctx);
        boolean changed = false;
        for (Item it : items) {
            if (STATUS_DOWNLOADING.equals(it.status)) {
                it.status = STATUS_QUEUED;
                changed = true;
            }
        }
        if (changed) save(ctx, items);
    }

    /**
     * Marks an item queued. With priority=true it goes to the very front of the queue:
     * addedAt becomes one less than the smallest addedAt of all items, so it is strictly
     * ahead of everything else (including previously prioritised or requeued items).
     */
    public static synchronized void queueForStart(Context ctx, String id, boolean priority) {
        if (id == null) return;
        List<Item> items = load(ctx);
        long minAddedAt = Long.MAX_VALUE;
        for (Item it : items) {
            if (it.addedAt < minAddedAt) minAddedAt = it.addedAt;
        }
        for (Item it : items) {
            if (id.equals(it.id)) {
                it.status = STATUS_QUEUED;
                it.note = "";
                if (priority) {
                    it.addedAt = (minAddedAt == Long.MAX_VALUE) ? 0 : minAddedAt - 1;
                } else {
                    it.addedAt = System.currentTimeMillis();
                }
                save(ctx, items);
                return;
            }
        }
    }

    /** Updates an existing item's file and folder, and puts it at the end of the queue. */
    public static synchronized void requeueWith(Context ctx, String id, String destDir,
                                                String name, long size, String subs,
                                                String moveFrom, boolean overwrite) {
        if (id == null) return;
        List<Item> items = load(ctx);
        for (Item it : items) {
            if (id.equals(it.id)) {
                it.destDir = destDir;
                it.name = name;
                it.size = size;
                it.subs = subs == null ? "" : subs;
                it.moveFrom = moveFrom == null ? "" : moveFrom;
                it.overwrite = overwrite;
                it.note = "";
                it.status = STATUS_QUEUED;
                it.addedAt = System.currentTimeMillis();
                save(ctx, items);
                return;
            }
        }
    }

    public static synchronized void remove(Context ctx, String id) {
        if (id == null) return;
        List<Item> items = load(ctx);
        List<Item> keep = new ArrayList<Item>();
        for (Item it : items) {
            if (!id.equals(it.id)) keep.add(it);
        }
        save(ctx, keep);
    }

    public static synchronized Item find(Context ctx, String id) {
        if (id == null) return null;
        for (Item it : load(ctx)) {
            if (id.equals(it.id)) return it;
        }
        return null;
    }

    public static synchronized Item findByHashIdx(Context ctx, String hash, int idx) {
        if (hash == null) return null;
        for (Item it : load(ctx)) {
            if (hash.equals(it.hash) && it.idx == idx) return it;
        }
        return null;
    }

    private static List<Item> migrateLegacy(Context ctx, SharedPreferences p) {
        List<Item> out = new ArrayList<Item>();
        String hash = p.getString("last_hash", null);
        String name = p.getString("last_name", null);
        String dest = p.getString("last_dest_dir", null);
        if (hash == null || name == null || dest == null) return out;
        Item it = new Item();
        it.id = UUID.randomUUID().toString();
        it.hash = hash;
        it.idx = p.getInt("last_idx", 0);
        it.name = name;
        it.size = p.getLong("last_size", 0);
        it.destDir = dest;
        it.subs = p.getString("last_subs", "");
        it.addedAt = System.currentTimeMillis();
        it.status = STATUS_PAUSED;
        it.note = "";
        out.add(it);
        return out;
    }
}
