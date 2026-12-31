package com.stremiograb;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Talks to Stremio's built-in streaming server on 127.0.0.1:11470 to discover what is
 * currently being played. The same server also hands out the video bytes over HTTP, which
 * is what DownloadService uses.
 */
public class StremioServer {
    public static final String BASE = "http://127.0.0.1:11470";

    public static class FileEntry {
        public int idx;
        public String name;
        public String path;
        public long length;
    }

    public static class StreamInfo {
        public String infoHash;
        public String torrentName;
        public String fileName;
        public String filePath;
        public int fileIdx;
        public long length;
        public long downloaded;
        public double streamProgress; // 0..1
        public int peers;
        public double speed; // bytes/sec
        public String url;
        /** Whether the torrent has other videos that this could be instead. */
        public boolean guessed;
        /** This video's subtitle files from the same torrent, as "idx\tname". */
        public List<String> subtitles = new ArrayList<String>();
        /** Where the engine looks for people sharing it, as "tracker:udp://…". */
        public List<String> sources = new ArrayList<String>();
    }

    public static String urlEncodeSegment(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    private static String httpGet(String urlStr, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(Math.min(timeoutMs, 3000));
        c.setReadTimeout(timeoutMs);
        c.setUseCaches(false);
        c.setRequestProperty("Accept", "application/json");
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " from Stremio server");
            }
            InputStream in = c.getInputStream();
            try {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                }
                return bo.toString("UTF-8");
            } finally {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
        } finally {
            c.disconnect();
        }
    }

    public static JSONObject fetchAllStats() throws Exception {
        return new JSONObject(httpGet(BASE + "/stats.json", 3000));
    }

    private static String extOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot).toLowerCase() : "";
    }

    /**
     * Finds the file Stremio is currently playing.
     *
     * @param previousProgress map of "infoHash:fileIdx" -> streamProgress from the previous
     *                         poll; updated in place so the next call can detect which
     *                         file's progress is advancing.
     * @return stream info, or null if no engine with metadata is present
     */
    public static StreamInfo findCurrentStream(Map<String, Double> previousProgress) throws Exception {
        return findCurrentStream(previousProgress, null, null);
    }

    /**
     * @param excludedHashes     torrent hashes belonging to Grabber's own unfinished
     *                           downloads (they are streams too, but not necessarily
     *                           what Stremio's player is playing).
     * @param activeDownloadHash hash of the download Grabber is streaming right now, or
     *                           null if Grabber itself has no open stream.
     */
    public static StreamInfo findCurrentStream(Map<String, Double> previousProgress,
                                               java.util.Set<String> excludedHashes,
                                               String activeDownloadHash) throws Exception {
        JSONObject root = fetchAllStats();

        JSONObject bestEng = null;
        String bestHash = null;
        double bestScore = -1;

        // Pass 1: engines that aren't ours at all.
        // Pass 2: an engine that is also one of our downloads, but only when it has a
        //         stream that isn't Grabber's own — e.g. the movie being downloaded is
        //         also currently playing in Stremio (2 open streams instead of 1).
        for (int pass = 0; pass < 2 && bestEng == null; pass++) {
            Iterator<String> it = root.keys();
            while (it.hasNext()) {
                String hash = it.next();
                String lower = hash.toLowerCase();
                boolean excluded = excludedHashes != null && excludedHashes.contains(lower);
                if (pass == 0 && excluded) continue;
                if (pass == 1 && !excluded) continue;
                JSONObject eng = root.optJSONObject(hash);
                if (eng == null) continue;
                JSONArray files = eng.optJSONArray("files");
                if (files == null || files.length() == 0) continue; // metadata not loaded yet

                JSONArray sel = eng.optJSONArray("selections");
                int selCount = sel == null ? 0 : sel.length();
                if (pass == 1) {
                    boolean ourStreamHere = activeDownloadHash != null
                            && activeDownloadHash.equalsIgnoreCase(hash);
                    int needed = ourStreamHere ? 2 : 1;
                    if (selCount < needed) continue;
                }

                double downloaded = eng.optDouble("downloaded", 0);
                double speed = eng.optDouble("downloadSpeed", 0);
                int peers = eng.optInt("peers", 0);
                boolean hasSelection = selCount > 0;

                double score = (hasSelection ? 1e7 : 0)
                        + (speed > 0 ? 5e6 : 0)
                        + (peers > 0 ? 1e6 : 0)
                        + Math.min(downloaded, 9e5);
                if (score > bestScore) {
                    bestScore = score;
                    bestEng = eng;
                    bestHash = hash;
                }
            }
        }
        if (bestEng == null) return null;

        List<FileEntry> entries = filesOf(bestEng);
        if (entries.isEmpty()) return null;
        List<FileEntry> candidates = videosBySize(entries);

        int limit = Math.min(candidates.size(), 5);
        List<StreamInfo> infos = new ArrayList<StreamInfo>();
        Map<String, Double> newProg = new LinkedHashMap<String, Double>();

        for (int i = 0; i < limit; i++) {
            FileEntry fe = candidates.get(i);
            StreamInfo si = new StreamInfo();
            si.infoHash = bestHash;
            si.fileIdx = fe.idx;
            si.torrentName = bestEng.optString("name", fe.name);
            si.fileName = fe.name;
            si.filePath = fe.path;
            si.length = fe.length;
            si.downloaded = bestEng.optLong("downloaded", 0);
            si.peers = bestEng.optInt("peers", 0);
            si.speed = bestEng.optDouble("downloadSpeed", 0);
            si.streamProgress = 0;
            try {
                JSONObject st = new JSONObject(httpGet(
                        BASE + "/" + bestHash + "/" + fe.idx + "/stats.json", 2500));
                if (st.has("streamProgress")) {
                    si.streamProgress = st.optDouble("streamProgress", 0);
                }
                String sn = st.optString("streamName", "");
                if (sn.length() > 0) si.fileName = sn;
                long sl = st.optLong("streamLen", 0);
                if (sl > 0) si.length = sl;
                String tn = st.optString("name", "");
                if (tn.length() > 0) si.torrentName = tn;
            } catch (Exception ignored) {
            }
            newProg.put(bestHash + ":" + fe.idx, si.streamProgress);
            infos.add(si);
        }

        StreamInfo chosen = null;

        // 1) The file whose download progress moved since the last poll is the one playing.
        double bestDelta = 0;
        if (previousProgress != null) {
            for (StreamInfo si : infos) {
                Double old = previousProgress.get(si.infoHash + ":" + si.fileIdx);
                if (old == null) continue;
                double delta = si.streamProgress - old;
                if (Math.abs(delta) > 1e-9 && Math.abs(delta) > bestDelta) {
                    bestDelta = Math.abs(delta);
                    chosen = si;
                }
            }
        }

        // 2) Only one video candidate: it must be the one.
        if (chosen == null && infos.size() == 1) {
            chosen = infos.get(0);
        }

        // 3) Fall back to the largest partially-downloaded video file.
        if (chosen == null) {
            StreamInfo partial = null;
            for (StreamInfo si : infos) {
                if (si.streamProgress > 0 && si.streamProgress < 0.9999) {
                    if (partial == null || si.streamProgress > partial.streamProgress) {
                        partial = si;
                    }
                }
            }
            if (partial != null) chosen = partial;
        }

        // 4) Last resort: first candidate (largest video file).
        if (chosen == null) chosen = infos.get(0);

        if (previousProgress != null) {
            previousProgress.clear();
            previousProgress.putAll(newProg);
        }

        addExtras(chosen, bestEng, entries);
        return chosen;
    }

    /**
     * One particular file of a torrent the engine has open.
     *
     * @param which its number in the torrent, or its name; if that isn't there, the largest video
     * @return null if the engine doesn't have that torrent, or doesn't know its files yet
     */
    public static StreamInfo find(String hash, String which) throws Exception {
        String json = httpGet(BASE + "/" + hash + "/stats.json", 3000).trim();
        if (!json.startsWith("{")) return null;
        JSONObject eng = new JSONObject(json);
        List<FileEntry> entries = filesOf(eng);
        if (entries.isEmpty()) return null;
        FileEntry fe = null;
        for (FileEntry e : entries) {
            if (which.equals(Integer.toString(e.idx))) fe = e;
        }
        for (int i = 0; fe == null && i < entries.size(); i++) {
            if (which.equals(entries.get(i).name)) fe = entries.get(i);
        }
        StreamInfo si = new StreamInfo();
        if (fe == null) {
            List<FileEntry> videos = videosBySize(entries);
            fe = videos.get(0);
            si.guessed = videos.size() > 1;
        }
        si.infoHash = hash;
        si.fileIdx = fe.idx;
        si.torrentName = eng.optString("name", fe.name);
        si.fileName = fe.name;
        si.filePath = fe.path;
        si.length = fe.length;
        addExtras(si, eng, entries);
        return si;
    }

    private static List<FileEntry> filesOf(JSONObject eng) {
        List<FileEntry> entries = new ArrayList<FileEntry>();
        JSONArray files = eng.optJSONArray("files");
        for (int i = 0; files != null && i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f == null) continue;
            FileEntry fe = new FileEntry();
            fe.idx = i;
            fe.name = f.optString("name", "file " + i);
            fe.path = f.optString("path", fe.name);
            fe.length = f.optLong("length", 0);
            entries.add(fe);
        }
        return entries;
    }

    /** The videos, largest first; everything if there are none. */
    private static List<FileEntry> videosBySize(List<FileEntry> entries) {
        List<FileEntry> candidates = new ArrayList<FileEntry>();
        for (FileEntry fe : entries) {
            if (SubtitleMatcher.isVideo(fe.name)) candidates.add(fe);
        }
        if (candidates.isEmpty()) candidates.addAll(entries);
        Collections.sort(candidates, new Comparator<FileEntry>() {
            @Override
            public int compare(FileEntry a, FileEntry b) {
                return Long.compare(b.length, a.length);
            }
        });
        return candidates;
    }

    private static void addExtras(StreamInfo chosen, JSONObject eng, List<FileEntry> entries) {
        chosen.url = BASE + "/" + chosen.infoHash + "/" + chosen.fileIdx + "/"
                + urlEncodeSegment(chosen.fileName);
        JSONObject opts = eng.optJSONObject("opts");
        JSONObject search = opts == null ? null : opts.optJSONObject("peerSearch");
        JSONArray from = search == null ? null : search.optJSONArray("sources");
        for (int i = 0; from != null && i < from.length(); i++) {
            chosen.sources.add(from.optString(i));
        }
        // Collect the subtitle files that go with this video. A series pack carries
        // subtitles for every episode, so only this episode's are kept.
        List<String> allPaths = new ArrayList<String>();
        for (FileEntry fe : entries) allPaths.add(fe.path);
        for (FileEntry fe : entries) {
            if (SubtitleMatcher.isSubtitle(fe.name)
                    && SubtitleMatcher.belongsTo(fe.path, chosen.filePath, allPaths)) {
                chosen.subtitles.add(fe.idx + "\t" + fe.name);
            }
        }
    }

    @SuppressWarnings("unused")
    private static Map<String, Double> emptyMap() {
        return new HashMap<String, Double>();
    }
}
