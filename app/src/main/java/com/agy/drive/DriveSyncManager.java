package com.agy.drive;

import com.agy.util.AtomicFileWriter;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mirrors one Drive folder into app-private storage and syncs it both ways.
 * The core opens the mirror as a normal local workspace, so agent reads and
 * writes stay unchanged; this class only moves bytes to and from Drive.
 *
 * <p>Conflict policy: when both sides changed since the last sync, the local
 * file is uploaded and the remote copy is kept beside it as
 * {@code <name>.drive-conflict}. A truncated listing never deletes or uploads,
 * so a partial read cannot wipe the workspace.
 */
public final class DriveSyncManager {

    public interface Progress {
        void onProgress(int done, int total, String label);
    }

    static final int MAX_FILES = 1500;
    static final long MAX_BYTES = 8L * 1024L * 1024L;
    private static final int MAX_DEPTH = 12;

    private final DrivePaths paths;
    private final DriveClient client;

    public DriveSyncManager(DrivePaths paths, DriveClient client) {
        this.paths = paths;
        this.client = client;
    }

    public JSONObject listWorkspaces() throws Exception {
        String root = client.ensureAppRoot();
        JSONObject out = new JSONObject();
        out.put("rootId", root);
        out.put("entries", foldersOf(client.listChildren(root)));
        return out;
    }

    public JSONObject browse(String folderId) throws Exception {
        String id = (folderId == null || folderId.isEmpty()) ? "root" : folderId;
        JSONObject meta = client.getFile(id);
        if (meta.optBoolean("trashed", false)) {
            throw DriveException.of("not_found");
        }
        JSONObject out = new JSONObject();
        out.put("folderId", id);
        out.put("name", meta.optString("name", ""));
        out.put("entries", summarize(client.listChildren(id)));
        return out;
    }

    public JSONObject createWorkspace(String name) throws Exception {
        String clean = cleanName(name);
        String root = client.ensureAppRoot();
        JSONObject existing = client.findChildFolder(root, clean);
        if (existing != null) {
            return open(existing.getString("id"));
        }
        JSONObject created = client.createFolder(root, clean);
        return open(created.getString("id"));
    }

    public JSONObject open(String folderId) throws Exception {
        requireId(folderId);
        JSONObject meta = client.getFile(folderId);
        if (!DriveClient.FOLDER_MIME.equals(meta.optString("mimeType")) || meta.optBoolean("trashed")) {
            throw DriveException.of("not_a_folder");
        }
        String name = meta.optString("name", "workspace");
        File mirror = paths.mirrorDir(folderId, name);
        if (!mirror.isDirectory() && !mirror.mkdirs()) {
            throw DriveException.of("local_io");
        }
        writeActive(folderId, name, mirror, 0);
        JSONObject result = sync(folderId, null);
        result.put("localPath", mirror.getAbsolutePath());
        result.put("name", name);
        result.put("folderId", folderId);
        return result;
    }

    public JSONObject syncActive(Progress progress) throws Exception {
        JSONObject active = readActive();
        if (active == null) {
            throw DriveException.of("no_active_workspace");
        }
        return sync(active.getString("folderId"), progress);
    }

    public JSONObject sync(String folderId, Progress progress) throws Exception {
        requireId(folderId);
        paths.ensureDirs();
        JSONObject state = readState(folderId);
        String name = state.optString("name", "workspace");
        File mirror = new File(state.optString("localPath", ""));
        if (!mirror.isDirectory()) {
            JSONObject meta = client.getFile(folderId);
            name = meta.optString("name", name);
            mirror = paths.mirrorDir(folderId, name);
            if (!mirror.isDirectory() && !mirror.mkdirs()) {
                throw DriveException.of("local_io");
            }
        }
        String canonicalRoot = mirror.getCanonicalPath();

        Listing listing = new Listing();
        collect(folderId, "", 0, listing);
        Map<String, File> local = new LinkedHashMap<String, File>();
        walkLocal(mirror, "", local);

        JSONObject files = state.optJSONObject("files");
        if (files == null) {
            files = new JSONObject();
        }
        int downloaded = 0;
        int uploaded = 0;
        int deleted = 0;
        int conflicts = 0;
        int skipped = listing.skipped;
        int done = 0;
        int total = listing.files.size() + local.size();

        if (!listing.truncated) {
            for (Map.Entry<String, Remote> entry : listing.files.entrySet()) {
                done++;
                report(progress, done, total, entry.getKey());
                Remote remote = entry.getValue();
                if (remote.size > MAX_BYTES) {
                    skipped++;
                    continue;
                }
                File dest = resolve(canonicalRoot, entry.getKey());
                JSONObject known = files.optJSONObject(entry.getKey());
                boolean remoteChanged = known != null && changedRemote(remote, known);
                boolean localChanged = known != null && dest.isFile()
                        && dest.lastModified() > known.optLong("localMtime") + 1500L;
                if (!dest.isFile()) {
                    // A known local file that disappeared, with an unchanged remote,
                    // is a local delete. Pass 3 trashes it. Anything else is new
                    // remote content and is downloaded.
                    if (known != null && !remoteChanged) {
                        continue;
                    }
                    downloadTo(remote, dest);
                    remember(files, entry.getKey(), remote, dest);
                    downloaded++;
                } else if (known == null) {
                    if (remote.md5 != null && !remote.md5.isEmpty() && remote.md5.equals(md5(dest))) {
                        remember(files, entry.getKey(), remote, dest);
                    } else {
                        byte[] data = readSmall(dest);
                        JSONObject updated = client.updateContent(remote.id, data);
                        remember(files, entry.getKey(), fromUpload(remote, updated), dest);
                        uploaded++;
                    }
                } else if (localChanged && remoteChanged) {
                    File conflict = conflictFile(dest);
                    client.download(remote.id, conflict);
                    byte[] data = readSmall(dest);
                    JSONObject updated = client.updateContent(remote.id, data);
                    remember(files, entry.getKey(), fromUpload(remote, updated), dest);
                    conflicts++;
                    uploaded++;
                } else if (localChanged) {
                    byte[] data = readSmall(dest);
                    JSONObject updated = client.updateContent(remote.id, data);
                    remember(files, entry.getKey(), fromUpload(remote, updated), dest);
                    uploaded++;
                } else if (remoteChanged) {
                    downloadTo(remote, dest);
                    remember(files, entry.getKey(), remote, dest);
                    downloaded++;
                }
            }

            Iterator<String> keys = files.keys();
            List<String> tracked = new ArrayList<String>();
            while (keys.hasNext()) {
                tracked.add(keys.next());
            }
            for (String rel : tracked) {
                if (local.containsKey(rel) || listing.files.containsKey(rel)) {
                    continue;
                }
                files.remove(rel);
            }
            for (Map.Entry<String, File> entry : local.entrySet()) {
                if (listing.files.containsKey(entry.getKey()) || skipName(entry.getValue().getName())) {
                    continue;
                }
                File file = entry.getValue();
                if (file.length() > MAX_BYTES) {
                    skipped++;
                    continue;
                }
                done++;
                report(progress, done, total, entry.getKey());
                JSONObject known = files.optJSONObject(entry.getKey());
                if (known != null && !listing.files.containsKey(entry.getKey())) {
                    boolean localChanged = file.lastModified() > known.optLong("localMtime") + 1500L;
                    if (!localChanged) {
                        if (file.delete()) {
                            files.remove(entry.getKey());
                            deleted++;
                        }
                        continue;
                    }
                }
                byte[] data = readSmall(file);
                String parent = ensureParent(listing, folderId, entry.getKey());
                JSONObject created = client.createFile(parent, file.getName(), data);
                Remote remote = new Remote();
                remote.id = created.optString("id");
                remote.md5 = created.optString("md5Checksum", md5(file));
                remote.modified = created.optString("modifiedTime", "");
                remember(files, entry.getKey(), remote, file);
                uploaded++;
            }
            for (String rel : tracked) {
                JSONObject known = files.optJSONObject(rel);
                if (known == null || local.containsKey(rel) || !listing.files.containsKey(rel)) {
                    continue;
                }
                boolean remoteChanged = changedRemote(listing.files.get(rel), known);
                if (remoteChanged) {
                    File dest = resolve(canonicalRoot, rel);
                    downloadTo(listing.files.get(rel), dest);
                    remember(files, rel, listing.files.get(rel), dest);
                    downloaded++;
                } else {
                    client.trash(known.optString("id"));
                    files.remove(rel);
                    deleted++;
                }
            }
        } else {
            skipped += listing.files.size();
        }

        state.put("folderId", folderId);
        state.put("name", name);
        state.put("localPath", mirror.getAbsolutePath());
        state.put("files", files);
        state.put("updatedAt", System.currentTimeMillis());
        writeState(folderId, state);
        writeActive(folderId, name, mirror, System.currentTimeMillis());

        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("folderId", folderId);
        result.put("name", name);
        result.put("localPath", mirror.getAbsolutePath());
        result.put("downloaded", downloaded);
        result.put("uploaded", uploaded);
        result.put("deleted", deleted);
        result.put("conflicts", conflicts);
        result.put("skipped", skipped);
        result.put("truncated", listing.truncated);
        return result;
    }

    public JSONObject readActive() {
        return readJson(paths.activeFile());
    }

    public void clearActive() {
        File file = paths.activeFile();
        if (file.isFile()) {
            file.delete();
        }
    }

    private void collect(String folderId, String prefix, int depth, Listing listing) throws Exception {
        if (listing.truncated || depth > MAX_DEPTH) {
            if (depth > MAX_DEPTH) {
                listing.truncated = true;
            }
            return;
        }
        org.json.JSONArray children = client.listChildren(folderId);
        for (int i = 0; i < children.length(); i++) {
            JSONObject child = children.getJSONObject(i);
            String name = child.optString("name", "");
            if (!safeSegment(name)) {
                listing.skipped++;
                continue;
            }
            String rel = prefix.isEmpty() ? name : prefix + "/" + name;
            String mime = child.optString("mimeType", "");
            if (DriveClient.FOLDER_MIME.equals(mime)) {
                if (skipName(name)) {
                    listing.skipped++;
                    continue;
                }
                listing.dirs.put(rel, child.optString("id"));
                collect(child.optString("id"), rel, depth + 1, listing);
                continue;
            }
            if (mime.startsWith("application/vnd.google-apps.")) {
                listing.skipped++;
                continue;
            }
            if (listing.files.size() >= MAX_FILES) {
                listing.truncated = true;
                return;
            }
            Remote remote = new Remote();
            remote.id = child.optString("id");
            remote.md5 = child.optString("md5Checksum", "");
            remote.modified = child.optString("modifiedTime", "");
            remote.size = child.optLong("size", 0L);
            listing.files.put(rel, remote);
        }
    }

    private String ensureParent(Listing listing, String workspaceId, String rel) throws Exception {
        int slash = rel.lastIndexOf('/');
        if (slash < 0) {
            return workspaceId;
        }
        return ensureDir(listing, workspaceId, rel.substring(0, slash));
    }

    private String ensureDir(Listing listing, String workspaceId, String rel) throws Exception {
        String known = listing.dirs.get(rel);
        if (known != null && !known.isEmpty()) {
            return known;
        }
        int slash = rel.lastIndexOf('/');
        String parent = slash < 0 ? workspaceId : ensureDir(listing, workspaceId, rel.substring(0, slash));
        String name = slash < 0 ? rel : rel.substring(slash + 1);
        JSONObject created = client.createFolder(parent, name);
        String id = created.getString("id");
        listing.dirs.put(rel, id);
        return id;
    }

    private void walkLocal(File dir, String prefix, Map<String, File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) {
            return;
        }
        for (File child : kids) {
            if (child.getName().endsWith(".agy-drive-tmp") || child.getName().endsWith(".drive-conflict")) {
                continue;
            }
            String rel = prefix.isEmpty() ? child.getName() : prefix + "/" + child.getName();
            if (child.isDirectory()) {
                if (!skipName(child.getName())) {
                    walkLocal(child, rel, out);
                }
                continue;
            }
            if (child.isFile() && safeSegment(child.getName()) && out.size() < MAX_FILES * 2) {
                out.put(rel, child);
            }
        }
    }

    private void downloadTo(Remote remote, File dest) throws Exception {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw DriveException.of("local_io");
        }
        client.download(remote.id, dest);
    }

    private static void remember(JSONObject files, String rel, Remote remote, File local) throws Exception {
        JSONObject entry = new JSONObject();
        entry.put("id", remote.id);
        entry.put("md5", remote.md5 == null ? "" : remote.md5);
        entry.put("remoteModified", remote.modified == null ? "" : remote.modified);
        entry.put("localMtime", local.lastModified());
        files.put(rel, entry);
    }

    private static boolean changedRemote(Remote remote, JSONObject known) {
        String md5 = remote.md5 == null ? "" : remote.md5;
        if (!md5.isEmpty()) {
            return !md5.equals(known.optString("md5", ""));
        }
        return !remote.modified.equals(known.optString("remoteModified", ""));
    }

    private static Remote fromUpload(Remote previous, JSONObject updated) {
        Remote remote = new Remote();
        remote.id = updated.optString("id", previous.id);
        remote.md5 = updated.optString("md5Checksum", previous.md5);
        remote.modified = updated.optString("modifiedTime", previous.modified);
        remote.size = previous.size;
        return remote;
    }

    private static File conflictFile(File original) {
        File parent = original.getParentFile();
        String name = original.getName() + ".drive-conflict";
        File file = new File(parent, name);
        if (!file.exists()) {
            return file;
        }
        return new File(parent, original.getName() + ".drive-conflict-" + System.currentTimeMillis());
    }

    private static byte[] readSmall(File file) throws Exception {
        if (file.length() > MAX_BYTES) {
            throw DriveException.of("file_too_large");
        }
        byte[] data = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
        }
        return data;
    }

    static String md5(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("MD5");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                digest.update(buf, 0, n);
            }
        }
        byte[] raw = digest.digest();
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[raw.length * 2];
        for (int i = 0; i < raw.length; i++) {
            int v = raw[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    private File resolve(String canonicalRoot, String rel) throws Exception {
        File file = new File(canonicalRoot, rel);
        String child = file.getCanonicalPath();
        if (!child.equals(canonicalRoot) && !child.startsWith(canonicalRoot + File.separator)) {
            throw DriveException.of("bad_path");
        }
        return file;
    }

    private JSONObject readState(String folderId) {
        JSONObject state = readJson(paths.stateFile(folderId));
        return state == null ? new JSONObject() : state;
    }

    private void writeState(String folderId, JSONObject state) {
        paths.ensureDirs();
        AtomicFileWriter.writeText(paths.stateFile(folderId), state.toString());
    }

    private void writeActive(String folderId, String name, File mirror, long syncedAt) throws Exception {
        JSONObject active = new JSONObject();
        active.put("folderId", folderId);
        active.put("name", name);
        active.put("localPath", mirror.getAbsolutePath());
        active.put("lastSyncAt", syncedAt);
        paths.ensureDirs();
        AtomicFileWriter.writeText(paths.activeFile(), active.toString());
    }

    private static JSONObject readJson(File file) {
        if (file == null || !file.isFile() || file.length() > 2 * 1024 * 1024) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            return new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static org.json.JSONArray foldersOf(org.json.JSONArray children) throws Exception {
        org.json.JSONArray out = new org.json.JSONArray();
        for (int i = 0; i < children.length(); i++) {
            JSONObject child = children.getJSONObject(i);
            if (DriveClient.FOLDER_MIME.equals(child.optString("mimeType"))) {
                out.put(brief(child, true));
            }
        }
        return out;
    }

    private static org.json.JSONArray summarize(org.json.JSONArray children) throws Exception {
        org.json.JSONArray out = new org.json.JSONArray();
        for (int i = 0; i < children.length(); i++) {
            JSONObject child = children.getJSONObject(i);
            boolean folder = DriveClient.FOLDER_MIME.equals(child.optString("mimeType"));
            out.put(brief(child, folder));
        }
        return out;
    }

    private static JSONObject brief(JSONObject child, boolean folder) throws Exception {
        JSONObject item = new JSONObject();
        item.put("id", child.optString("id"));
        item.put("name", child.optString("name"));
        item.put("folder", folder);
        item.put("modifiedTime", child.optString("modifiedTime", ""));
        item.put("size", child.optLong("size", 0L));
        return item;
    }

    static String cleanName(String name) throws DriveException {
        if (name == null) {
            throw DriveException.of("bad_name");
        }
        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 80 || trimmed.contains("/") || trimmed.contains("\\")
                || trimmed.contains("'") || !safeSegment(trimmed)) {
            throw DriveException.of("bad_name");
        }
        return trimmed;
    }

    static void requireId(String id) throws DriveException {
        if (id == null || id.isEmpty() || id.length() > 200 || !safeId(id)) {
            throw DriveException.of("bad_id");
        }
    }

    static boolean safeId(String id) {
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c <= 0x20 || c == '\'' || c == '"' || c == '\\' || c == '/' || c == '&' || c == '?') {
                return false;
            }
        }
        return true;
    }

    static boolean safeSegment(String name) {
        if (name == null || name.isEmpty() || name.length() > 120) {
            return false;
        }
        if (".".equals(name) || "..".equals(name) || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) < 0x20) {
                return false;
            }
        }
        return true;
    }

    static boolean skipName(String name) {
        return ".git".equals(name) || "node_modules".equals(name) || ".gradle".equals(name)
                || "__pycache__".equals(name);
    }

    private static void report(Progress progress, int done, int total, String label) {
        if (progress != null) {
            progress.onProgress(done, total, label);
        }
    }

    private static final class Remote {
        String id;
        String md5;
        String modified;
        long size;
    }

    private static final class Listing {
        final Map<String, Remote> files = new LinkedHashMap<String, Remote>();
        final Map<String, String> dirs = new LinkedHashMap<String, String>();
        boolean truncated;
        int skipped;
    }
}
