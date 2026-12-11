package dev.pocketvm.phase0;

import android.content.Context;
import android.net.Uri;
import android.os.StatFs;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class GuestBundle {
    private static final String MANIFEST = "guest-manifest.txt";
    private static final String[] FILES = {"Image", "initrd", "cmdline", "base.qcow2", "data.qcow2"};
    private static final long RESERVED_BYTES = 512L * 1024 * 1024;

    interface Progress {
        void update(long copied, long total);
    }

    static File directory(Context context) {
        return new File(context.getFilesDir(), "guest-android15");
    }

    static boolean installed(Context context) {
        File dir = directory(context);
        for (String name : FILES) {
            if (!new File(dir, name).isFile()) {
                return false;
            }
        }
        return true;
    }

    static void install(Context context, Uri uri, Progress progress) throws IOException {
        File target = directory(context);
        if (target.exists()) {
            throw new IOException("已存在来宾镜像");
        }
        Map<String, Entry> expected = manifest(context);
        long total = 0;
        for (Entry entry : expected.values()) {
            total += entry.size;
        }
        if (new StatFs(context.getFilesDir().getAbsolutePath()).getAvailableBytes() < total + RESERVED_BYTES) {
            throw new IOException("可用存储不足，请为镜像和写入层腾出空间");
        }

        File stage = File.createTempFile("pvm-image-", ".part", context.getFilesDir());
        if (!stage.delete() || !stage.mkdir()) {
            throw new IOException("无法创建镜像导入目录");
        }
        try (InputStream raw = context.getContentResolver().openInputStream(uri)) {
            if (raw == null) {
                throw new IOException("无法读取所选镜像包");
            }
            try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(raw))) {
                unpack(zip, stage, expected, total, progress);
            }
            if (!new File(stage, "base.qcow2").setReadOnly()) {
                throw new IOException("设置基础盘只读属性失败");
            }
            if (!stage.renameTo(target)) {
                throw new IOException("保存镜像失败");
            }
        } finally {
            if (stage.isDirectory()) {
                for (String name : FILES) {
                    new File(stage, name).delete();
                }
                stage.delete();
            }
        }
    }

    private static Map<String, Entry> manifest(Context context) throws IOException {
        Map<String, Entry> expected = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                context.getAssets().open(MANIFEST), StandardCharsets.US_ASCII))) {
            for (String name : FILES) {
                String line = reader.readLine();
                String[] fields = line == null ? new String[0] : line.split(" ", -1);
                if (fields.length != 3 || !fields[0].matches("[0-9a-f]{64}")
                    || !fields[1].matches("[0-9]{1,10}") || !name.equals(fields[2])) {
                    throw new IOException("APK 内的镜像清单有误");
                }
                long size = Long.parseLong(fields[1]);
                if (size == 0 || size > 5L * 1024 * 1024 * 1024) {
                    throw new IOException("镜像清单含不支持的文件长度");
                }
                expected.put(name, new Entry(fields[0], size));
            }
            if (reader.readLine() != null) {
                throw new IOException("APK 内的镜像清单含多余条目");
            }
        }
        return expected;
    }

    private static void unpack(ZipInputStream zip, File stage, Map<String, Entry> remaining,
                               long total, Progress progress) throws IOException {
        byte[] buffer = new byte[1024 * 1024];
        long copied = 0;
        long lastUpdate = 0;
        ZipEntry member;
        while ((member = zip.getNextEntry()) != null) {
            String name = member.getName();
            Entry entry = remaining.remove(name);
            if (entry == null || member.isDirectory() || member.getSize() != entry.size) {
                throw new IOException("所选 ZIP 的文件或长度与 PocketVM 镜像清单不符");
            }
            MessageDigest hash = sha256();
            long written = 0;
            try (FileOutputStream output = new FileOutputStream(new File(stage, name))) {
                int count;
                while ((count = zip.read(buffer)) != -1) {
                    written += count;
                    if (written > entry.size) {
                        throw new IOException("镜像文件超过清单长度");
                    }
                    hash.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                    copied += count;
                    if (copied - lastUpdate >= 16L * 1024 * 1024) {
                        progress.update(copied, total);
                        lastUpdate = copied;
                    }
                }
                output.getFD().sync();
            }
            if (written != entry.size || !entry.sha.equals(hex(hash.digest()))) {
                throw new IOException("镜像 SHA-256 校验失败，请重新复制镜像包");
            }
            zip.closeEntry();
        }
        if (!remaining.isEmpty()) {
            throw new IOException("镜像包不完整");
        }
        progress.update(total, total);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    private static String hex(byte[] digest) {
        char[] result = new char[digest.length * 2];
        String alphabet = "0123456789abcdef";
        for (int i = 0; i < digest.length; i++) {
            int value = digest[i] & 255;
            result[i * 2] = alphabet.charAt(value >>> 4);
            result[i * 2 + 1] = alphabet.charAt(value & 15);
        }
        return new String(result);
    }

    private static final class Entry {
        final String sha;
        final long size;

        Entry(String sha, long size) {
            this.sha = sha;
            this.size = size;
        }
    }
}
