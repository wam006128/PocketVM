package dev.pocketvm.phase0;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Run the actual importer's ZIP validation on a local JVM with tiny synthetic payloads. */
public final class GuestBundleTest {
    private static final byte[] SAMPLE = {1, 2, 3, 4};
    private static Method unpack;
    private static Constructor<?> entry;
    private static Path root;

    public static void main(String[] args) throws Exception {
        root = Paths.get(args[0]).toRealPath();
        unpack = GuestBundle.class.getDeclaredMethod("unpack", ZipInputStream.class, File.class,
                Map.class, long.class, GuestBundle.Progress.class);
        unpack.setAccessible(true);
        entry = Class.forName("dev.pocketvm.phase0.GuestBundle$Entry")
                .getDeclaredConstructor(String.class, long.class);
        entry.setAccessible(true);
        check("valid", true, SAMPLE, "Image");
        check("traversal", false, SAMPLE, "../outside");
        check("absolute", false, SAMPLE, root.resolve("outside").toString());
        check("directory", false, new byte[0], "Image/");
        check("unexpected", false, SAMPLE, "Image", "extra");
        check("missing", false, SAMPLE);
        check("short", false, new byte[3], "Image");
        check("oversized", false, new byte[5], "Image");
        check("bad-digest", false, new byte[4], "Image");
        check("duplicate", false, SAMPLE, "Image", "Other");
    }

    private static void check(String label, boolean shouldPass, byte[] content, String... names) throws Exception {
        Path directory = Files.createDirectory(root.resolve(label));
        Path sentinel = root.resolve("outside");
        Files.write(sentinel, new byte[] {99});
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : names) {
                ZipEntry item = new ZipEntry(name);
                CRC32 crc = new CRC32();
                crc.update(content);
                item.setSize(content.length);
                item.setMethod(ZipEntry.STORED);
                item.setCrc(crc.getValue());
                zip.putNextEntry(item);
                zip.write(content);
                zip.closeEntry();
            }
        }
        byte[] archive = bytes.toByteArray();
        if (label.equals("duplicate")) {
            // ZipOutputStream itself rejects duplicate names, so replace both equal-length headers.
            archive = new String(archive, "ISO-8859-1").replace("Other", "Image").getBytes("ISO-8859-1");
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        StringBuilder digest = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(SAMPLE)) {
            digest.append(String.format(Locale.ROOT, "%02x", b & 255));
        }
        manifest.put("Image", entry.newInstance(digest.toString(), (long) SAMPLE.length));
        boolean passed = false;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            unpack.invoke(null, zip, directory.toFile(), manifest, (long) SAMPLE.length,
                    (GuestBundle.Progress) (copied, total) -> {});
            passed = true;
        } catch (InvocationTargetException error) {
            if (!(error.getCause() instanceof IOException)) throw error;
        }
        if (passed != shouldPass || !Arrays.equals(new byte[] {99}, Files.readAllBytes(sentinel))
                || (passed && !Arrays.equals(SAMPLE, Files.readAllBytes(directory.resolve("Image"))))) {
            throw new AssertionError(label);
        }
        System.out.println("PASS " + label);
    }
}
