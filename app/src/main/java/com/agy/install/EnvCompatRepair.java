package com.agy.install;

import android.content.Context;
import android.content.res.AssetManager;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import com.agy.util.AssetUnpacker;
import com.agy.util.AtomicFileWriter;
import com.agy.util.FileModeUtil;
import com.agy.util.IoUtil;
import com.agy.util.PathSafety;
import com.agy.util.Sha256;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * Repairs already-installed bionic prefixes offline without depending on
 * coreutils: installs missing OpenSSL 4 runtime libraries (libcrypto.so.4,
 * libssl.so.4) side-by-side with OpenSSL 3, and restores broken coreutils
 * from the bundled bootstrap if needed.
 */
public final class EnvCompatRepair {

    private static final String TAG = "EnvCompatRepair";
    private static final String[] OPENSSL4_LIBS = {
            "lib/libcrypto.so.4",
            "lib/libssl.so.4"
    };
    private static final String OPENSSL3_CRYPTO = "lib/libcrypto.so.3";
    private static final String COREUTILS_BIN = "bin/coreutils";
    private static final String COREUTILS_LIBEXEC_PREFIX = "libexec/coreutils/";
    private static final String DPKG_STATUS = "var/lib/dpkg/status";
    private static final String COREUTILS_META = "var/lib/pkg/installed/coreutils.meta";
    private static final int MAX_OUTPUT_BYTES = 4096;

    private EnvCompatRepair() {
    }

    /** Ensures OpenSSL 4 runtime libs exist alongside OpenSSL 3 without downgrading valid libs. */
    public static boolean ensureOpenSsl4Libs(Context context, AssetManager assets,
                                             File root, EnvBundleManifest manifest,
                                             boolean force) {
        if (force) {
            return installOpenSsl4Libs(context, assets, root, manifest, true);
        }
        boolean missing = false;
        for (String rel : OPENSSL4_LIBS) {
            if (!isValidElfFile(new File(root, rel))) {
                missing = true;
                break;
            }
        }
        if (!missing) {
            return false;
        }
        return installOpenSsl4Libs(context, assets, root, manifest, false);
    }

    /** Ensures OpenSSL 4 libs exist and verifies/repairs coreutils (ls, cat, mv, mkdir). */
    public static void ensureOpenSsl4AndCoreutils(Context context, AssetManager assets,
                                                  File prefix, String bootstrapAsset,
                                                  EnvBundleManifest manifest) {
        boolean libsInstalled = ensureOpenSsl4Libs(context, assets, prefix, manifest, false);
        ProbeResult result = coreutilsSmokeTest(context, prefix);
        if (result.ok) {
            if (libsInstalled) {
                Log.i(TAG, "OpenSSL 4 runtime libraries installed; coreutils healthy");
            }
            return;
        }
        Log.w(TAG, "coreutils smoke test failed: " + result.message);

        // If a partial/truncated OpenSSL 4 library passed the header check, refresh it once.
        if (!libsInstalled && mentionsOpenSsl4(result.message)) {
            installOpenSsl4Libs(context, assets, prefix, manifest, true);
            result = coreutilsSmokeTest(context, prefix);
            if (result.ok) {
                Log.i(TAG, "coreutils recovered after refreshing OpenSSL 4 libraries");
                return;
            }
            Log.w(TAG, "coreutils still failing after OpenSSL 4 refresh: " + result.message);
        }

        boolean restored = restoreCoreutilsFromBootstrap(context, assets, prefix, bootstrapAsset, manifest);
        if (restored) {
            ProbeResult after = coreutilsSmokeTest(context, prefix);
            if (after.ok) {
                Log.i(TAG, "coreutils recovered from bundled bootstrap");
            } else {
                Log.e(TAG, "coreutils still failing after bootstrap restore: " + after.message);
            }
        }
    }

    private static boolean mentionsOpenSsl4(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("libcrypto.so.4")
                || message.contains("libssl.so.4")
                || message.contains("CANNOT LINK EXECUTABLE");
    }

    private static boolean installOpenSsl4Libs(Context context, AssetManager assets,
                                               File root, EnvBundleManifest manifest,
                                               boolean force) {
        File tmp = null;
        int installed = 0;
        try {
            File stageDir = context.getCacheDir();
            if (stageDir == null || (!stageDir.isDirectory() && !stageDir.mkdirs())) {
                stageDir = root;
            }
            tmp = File.createTempFile("openssl4-compat", ".tar.gz", stageDir);
            AssetUnpacker.copyFile(assets, EnvPaths.ASSET_OPENSSL4_COMPAT, tmp);
            String actualSha = Sha256.of(tmp);
            if (!manifest.openssl4CompatSha256.equals(actualSha)) {
                throw new IOException("openssl4 compat sha256 mismatch: got " + actualSha
                        + " want " + manifest.openssl4CompatSha256);
            }
            try (InputStream raw = new FileInputStream(tmp);
                 InputStream in = new GZIPInputStream(new BufferedInputStream(raw, 1 << 16), 1 << 16)) {
                byte[] header = new byte[512];
                String pendingName = null;
                while (TarHeader.readBlock(in, header)) {
                    if (TarHeader.isZeroBlock(header)) {
                        break;
                    }
                    String name = TarHeader.readField(header, 0, 100);
                    long size = TarHeader.readOctal(header, 124, 12);
                    int type = header[156] & 0xff;
                    String dirPrefix = TarHeader.readField(header, 345, 155);
                    if (type == 0) {
                        type = '0';
                    }
                    if (type == 'L') {
                        pendingName = readEntryText(in, size);
                        continue;
                    }
                    if (type == 'K' || type == 'x' || type == 'g') {
                        skipEntry(in, size);
                        continue;
                    }
                    if (pendingName != null) {
                        name = pendingName;
                        pendingName = null;
                    }
                    if (dirPrefix != null && !dirPrefix.isEmpty()) {
                        name = dirPrefix + "/" + name;
                    }
                    String rel = TarPath.normalize(name);
                    if (rel == null || type != '0' || !isOpenSsl4Target(rel)) {
                        skipEntry(in, size);
                        continue;
                    }
                    File target = new File(root, rel);
                    if (!force && isValidElfFile(target)) {
                        skipEntry(in, size);
                        continue;
                    }
                    writeFileAtomically(root, target, in, size);
                    installed++;
                    Log.i(TAG, "installed compat library: " + target);
                }
            }
            if (installed == 0 && force) {
                throw new IOException("compat archive did not contain expected OpenSSL 4 libraries");
            }
            return installed > 0;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "failed to install OpenSSL 4 compatibility libraries: " + e.getMessage(), e);
        } finally {
            IoUtil.deleteQuietly(tmp);
        }
    }

    private static boolean isOpenSsl4Target(String rel) {
        for (String target : OPENSSL4_LIBS) {
            if (target.equals(rel)) {
                return true;
            }
        }
        return false;
    }

    private static boolean restoreCoreutilsFromBootstrap(Context context, AssetManager assets,
                                                         File prefix, String bootstrapAsset,
                                                         EnvBundleManifest manifest) {
        File tmp = null;
        boolean needCrypto3 = !isValidElfFile(new File(prefix, OPENSSL3_CRYPTO));
        boolean restoredBinary = false;
        int restoredLinks = 0;
        String bundledVersion = null;
        try {
            File stageDir = context.getCacheDir();
            if (stageDir == null || (!stageDir.isDirectory() && !stageDir.mkdirs())) {
                stageDir = prefix;
            }
            tmp = File.createTempFile("bootstrap-repair", ".tar", stageDir);
            AssetUnpacker.copyFile(assets, bootstrapAsset, tmp);
            String actualSha = Sha256.of(tmp);
            if (!manifest.bootstrapSha256.equals(actualSha)) {
                throw new IOException("bootstrap sha256 mismatch: got " + actualSha
                        + " want " + manifest.bootstrapSha256);
            }
            boolean gzip = isGzip(tmp);
            try (InputStream raw = new FileInputStream(tmp);
                 InputStream in = gzip
                         ? new GZIPInputStream(new BufferedInputStream(raw, 1 << 16), 1 << 16)
                         : new BufferedInputStream(raw, 1 << 16)) {
                byte[] header = new byte[512];
                String pendingName = null;
                while (TarHeader.readBlock(in, header)) {
                    if (TarHeader.isZeroBlock(header)) {
                        break;
                    }
                    String name = TarHeader.readField(header, 0, 100);
                    long size = TarHeader.readOctal(header, 124, 12);
                    int type = header[156] & 0xff;
                    String link = TarHeader.readField(header, 157, 100);
                    String dirPrefix = TarHeader.readField(header, 345, 155);
                    if (type == 0) {
                        type = '0';
                    }
                    if (type == 'L') {
                        pendingName = readEntryText(in, size);
                        continue;
                    }
                    if (type == 'K' || type == 'x' || type == 'g') {
                        skipEntry(in, size);
                        continue;
                    }
                    if (pendingName != null) {
                        name = pendingName;
                        pendingName = null;
                    }
                    if (dirPrefix != null && !dirPrefix.isEmpty()) {
                        name = dirPrefix + "/" + name;
                    }
                    String rel = TarPath.normalize(name);
                    if (rel == null) {
                        skipEntry(in, size);
                        continue;
                    }
                    if (type == '0' && DPKG_STATUS.equals(rel)) {
                        String status = readEntryText(in, size);
                        bundledVersion = parsePackageVersion(status, "coreutils");
                        continue;
                    }
                    if (type == '0' && needCrypto3 && OPENSSL3_CRYPTO.equals(rel)) {
                        writeFileAtomically(prefix, new File(prefix, rel), in, size);
                        needCrypto3 = false;
                        Log.i(TAG, "restored missing libcrypto.so.3 from bootstrap");
                        continue;
                    }
                    if (type == '0' && (COREUTILS_BIN.equals(rel)
                            || rel.startsWith(COREUTILS_LIBEXEC_PREFIX))) {
                        writeFileAtomically(prefix, new File(prefix, rel), in, size);
                        if (COREUTILS_BIN.equals(rel)) {
                            restoredBinary = true;
                        }
                        continue;
                    }
                    if (type == '2' && isCoreutilsAppletLink(rel, link)) {
                        skipEntry(in, size);
                        writeSymlinkAtomically(prefix, new File(prefix, rel), link);
                        restoredLinks++;
                        continue;
                    }
                    skipEntry(in, size);
                }
            }
            if (restoredBinary && bundledVersion != null && !bundledVersion.isEmpty()) {
                syncCoreutilsVersionMetadata(prefix, bundledVersion);
            }
            Log.i(TAG, "bootstrap coreutils restore finished: binary=" + restoredBinary
                    + " symlinks=" + restoredLinks + " version=" + bundledVersion);
            return restoredBinary || restoredLinks > 0;
        } catch (Exception e) {
            Log.e(TAG, "failed to restore coreutils from bootstrap: " + e.getMessage(), e);
            return false;
        } finally {
            IoUtil.deleteQuietly(tmp);
        }
    }

    private static boolean isCoreutilsAppletLink(String rel, String link) {
        if (!rel.startsWith("bin/") || rel.indexOf('/', 4) >= 0) {
            return false;
        }
        return "coreutils".equals(link)
                || "./coreutils".equals(link)
                || "../bin/coreutils".equals(link);
    }

    private static void syncCoreutilsVersionMetadata(File prefix, String version) {
        File meta = new File(prefix, COREUTILS_META);
        String content = "name=coreutils\nversion=" + version + "\narch=aarch64\n";
        AtomicFileWriter.writeText(meta, content);

        File statusFile = new File(prefix, DPKG_STATUS);
        if (!statusFile.isFile()) {
            return;
        }
        try (InputStream in = new FileInputStream(statusFile)) {
            String original = IoUtil.readAll(in, "UTF-8");
            String updated = replaceStanzaVersion(original, "coreutils", version);
            if (!updated.equals(original)) {
                AtomicFileWriter.writeText(statusFile, updated);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot update dpkg status version for coreutils: " + e.getMessage());
        }
    }

    private static String parsePackageVersion(String status, String targetPackage) {
        String pkg = null;
        String ver = null;
        String[] lines = status.split("\n", -1);
        for (int i = 0; i <= lines.length; i++) {
            String line = (i < lines.length) ? lines[i] : "";
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty()) {
                if (targetPackage.equals(pkg) && ver != null && !ver.isEmpty()) {
                    return ver;
                }
                pkg = null;
                ver = null;
            } else if (line.startsWith("Package: ")) {
                pkg = line.substring("Package: ".length()).trim();
            } else if (line.startsWith("Version: ")) {
                ver = line.substring("Version: ".length()).trim();
            }
        }
        return null;
    }

    private static String replaceStanzaVersion(String status, String targetPackage, String newVer) {
        String[] stanzas = status.split("\n\n", -1);
        StringBuilder out = new StringBuilder(status.length() + 32);
        for (int i = 0; i < stanzas.length; i++) {
            if (i > 0) {
                out.append("\n\n");
            }
            String stanza = stanzas[i];
            boolean matches = false;
            String[] lines = stanza.split("\n", -1);
            for (String line : lines) {
                String trimmed = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
                if (("Package: " + targetPackage).equals(trimmed)) {
                    matches = true;
                    break;
                }
            }
            if (!matches) {
                out.append(stanza);
                continue;
            }
            for (int j = 0; j < lines.length; j++) {
                if (j > 0) {
                    out.append('\n');
                }
                String line = lines[j];
                if (line.startsWith("Version: ")) {
                    out.append("Version: ").append(newVer);
                } else {
                    out.append(line);
                }
            }
        }
        return out.toString();
    }

    private static ProbeResult coreutilsSmokeTest(Context context, File prefix) {
        File probeDir = new File(context.getCacheDir(), "agy-cu-probe-" + UUID.randomUUID());
        File src = new File(probeDir, "a");
        File dst = new File(probeDir, "b");
        try {
            File bin = new File(prefix, "bin");
            ProbeResult ls = runCoreutil(context, prefix, new File(bin, "ls"), "-d", prefix.getAbsolutePath());
            if (!ls.ok) {
                return ls;
            }
            ProbeResult cat = runCoreutil(context, prefix, new File(bin, "cat"), "/dev/null");
            if (!cat.ok) {
                return cat;
            }
            ProbeResult mkdir = runCoreutil(context, prefix, new File(bin, "mkdir"), "-p", probeDir.getAbsolutePath());
            if (!mkdir.ok) {
                return mkdir;
            }
            try (FileOutputStream out = new FileOutputStream(src)) {
                out.write('1');
            }
            ProbeResult mv = runCoreutil(context, prefix, new File(bin, "mv"), src.getAbsolutePath(), dst.getAbsolutePath());
            if (!mv.ok) {
                return mv;
            }
            if (!dst.isFile()) {
                return new ProbeResult(false, "mv did not create target file");
            }
            return new ProbeResult(true, "");
        } catch (IOException e) {
            return new ProbeResult(false, e.toString());
        } finally {
            IoUtil.deleteQuietly(src);
            IoUtil.deleteQuietly(dst);
            IoUtil.deleteQuietly(probeDir);
        }
    }

    private static ProbeResult runCoreutil(Context context, File prefix, File binary, String... args) {
        if (!binary.isFile()) {
            return new ProbeResult(false, "missing " + binary.getName());
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(binary.getAbsolutePath());
        for (String arg : args) {
            cmd.add(arg);
        }
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.directory(context.getFilesDir());
            builder.redirectErrorStream(true);
            builder.environment().put("PREFIX", prefix.getAbsolutePath());
            builder.environment().put("HOME", new File(prefix.getParentFile(), "home").getAbsolutePath());
            builder.environment().put("TMPDIR", new File(prefix, "tmp").getAbsolutePath());
            builder.environment().put("PATH", new File(prefix, "bin").getAbsolutePath() + ":/system/bin");
            builder.environment().put("LD_LIBRARY_PATH", new File(prefix, "lib").getAbsolutePath());
            File preload = new File(prefix, "lib/libtermux-exec.so");
            if (preload.isFile()) {
                builder.environment().put("LD_PRELOAD", preload.getAbsolutePath());
            }
            builder.environment().put("AGY_APPLICATION_ID", context.getPackageName());
            process = builder.start();
            final InputStream in = process.getInputStream();
            final ByteArrayOutputStream captured = new ByteArrayOutputStream();
            Thread drainer = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[1024];
                    int n;
                    try {
                        while ((n = in.read(buf)) >= 0) {
                            if (captured.size() < MAX_OUTPUT_BYTES) {
                                int remain = MAX_OUTPUT_BYTES - captured.size();
                                captured.write(buf, 0, Math.min(n, remain));
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }
            }, "CoreutilsProbeDrain");
            drainer.setDaemon(true);
            drainer.start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new ProbeResult(false, binary.getName() + " timed out");
            }
            try {
                drainer.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            int code = process.exitValue();
            if (code == 0) {
                return new ProbeResult(true, "");
            }
            String out = new String(captured.toByteArray(), StandardCharsets.UTF_8).trim();
            return new ProbeResult(false, binary.getName() + " exit=" + code
                    + (out.isEmpty() ? "" : ": " + out));
        } catch (Exception e) {
            if (process != null) {
                process.destroyForcibly();
            }
            return new ProbeResult(false, binary.getName() + ": " + e.getMessage());
        }
    }

    /** Lightweight structural ELF64 validation to detect missing or truncated libraries. */
    static boolean isValidElfFile(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        long fileLen = file.length();
        if (fileLen < 64) {
            return false;
        }
        byte[] hdr = new byte[64];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < hdr.length) {
                int n = in.read(hdr, off, hdr.length - off);
                if (n < 0) {
                    return false;
                }
                off += n;
            }
        } catch (IOException e) {
            return false;
        }
        if (hdr[0] != 0x7f || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') {
            return false;
        }
        int elfClass = hdr[4] & 0xff;
        int elfData = hdr[5] & 0xff;
        if (elfClass != 2 || elfData != 1) {
            return true;
        }
        long phOff = readU64LE(hdr, 32);
        long shOff = readU64LE(hdr, 40);
        int phEntSize = readU16LE(hdr, 54);
        int phNum = readU16LE(hdr, 56);
        int shEntSize = readU16LE(hdr, 58);
        int shNum = readU16LE(hdr, 60);
        if (phOff < 0 || shOff < 0) {
            return false;
        }
        if (phNum > 0) {
            long phEnd = phOff + (long) phEntSize * phNum;
            if (phEntSize <= 0 || phEnd < 0 || phEnd > fileLen) {
                return false;
            }
        }
        if (shNum > 0) {
            long shEnd = shOff + (long) shEntSize * shNum;
            if (shEntSize <= 0 || shEnd < 0 || shEnd > fileLen) {
                return false;
            }
        }
        return true;
    }

    private static int readU16LE(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static long readU64LE(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v |= ((long) (b[off + i] & 0xff)) << (8 * i);
        }
        return v;
    }

    private static void writeFileAtomically(File root, File target, InputStream in, long size)
            throws IOException {
        File parent = target.getParentFile();
        if (parent == null || (!PathSafety.isInside(root, parent))) {
            throw new IOException("unsafe repair target: " + target);
        }
        if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create dir: " + parent);
        }
        File tmp = File.createTempFile(target.getName() + ".", ".agy-tmp", parent);
        try {
            try (OutputStream out = new FileOutputStream(tmp)) {
                copyExactly(in, out, size);
                out.flush();
            }
            skipPadding(in, size);
            FileModeUtil.setExec(tmp);
            try {
                Os.rename(tmp.getAbsolutePath(), target.getAbsolutePath());
            } catch (ErrnoException e) {
                if (!tmp.renameTo(target)) {
                    throw new IOException("cannot atomically replace " + target + ": " + e.getMessage(), e);
                }
            }
        } catch (IOException | RuntimeException e) {
            IoUtil.deleteQuietly(tmp);
            throw e;
        }
    }

    private static void writeSymlinkAtomically(File root, File target, String linkTarget)
            throws IOException {
        File parent = target.getParentFile();
        if (parent == null || !PathSafety.isInside(root, parent)) {
            throw new IOException("unsafe repair symlink: " + target);
        }
        if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create dir: " + parent);
        }
        File tmp = new File(parent, target.getName() + ".agy-link-" + UUID.randomUUID());
        try {
            Os.symlink(linkTarget, tmp.getAbsolutePath());
            Os.rename(tmp.getAbsolutePath(), target.getAbsolutePath());
        } catch (ErrnoException e) {
            IoUtil.deleteQuietly(tmp);
            throw new IOException("cannot restore symlink " + target + " -> " + linkTarget, e);
        }
    }

    private static String readEntryText(InputStream in, long size) throws IOException {
        if (size < 0 || size > (8L << 20)) {
            throw new IOException("unreasonable tar entry size: " + size);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) size);
        copyExactly(in, out, size);
        skipPadding(in, size);
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        int nul = text.indexOf('\0');
        return nul >= 0 ? text.substring(0, nul) : text;
    }

    private static void copyExactly(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long remaining = size;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                throw new IOException("truncated tar entry");
            }
            out.write(buf, 0, n);
            remaining -= n;
        }
    }

    private static void skipEntry(InputStream in, long size) throws IOException {
        skipExactly(in, size);
        skipPadding(in, size);
    }

    private static void skipExactly(InputStream in, long size) throws IOException {
        byte[] buf = new byte[8192];
        long remaining = size;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) {
                throw new IOException("truncated tar entry");
            }
            remaining -= n;
        }
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) {
            skipExactly(in, pad);
        }
    }

    private static boolean isGzip(File file) {
        try (InputStream in = new FileInputStream(file)) {
            int b0 = in.read();
            int b1 = in.read();
            return b0 == 0x1f && b1 == 0x8b;
        } catch (IOException e) {
            return false;
        }
    }

    private static final class ProbeResult {
        final boolean ok;
        final String message;

        ProbeResult(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }
}
