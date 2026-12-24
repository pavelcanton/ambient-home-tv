import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/**
 * Unit & adversarial contract tests for launcher/scripts/build/PackDex.java.
 * Covers PROTO-015, BUG-012, BUG-016, BUG-014, BUG-017, BUG-003, PROTO-001, PROTO-002.
 */
public class PackDexTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void writeLe16(ByteArrayOutputStream baos, int v) {
        baos.write(v & 0xFF);
        baos.write((v >>> 8) & 0xFF);
    }

    private static void writeLe32(ByteArrayOutputStream baos, long v) {
        baos.write((int) (v & 0xFF));
        baos.write((int) ((v >>> 8) & 0xFF));
        baos.write((int) ((v >>> 16) & 0xFF));
        baos.write((int) ((v >>> 24) & 0xFF));
    }

    private static void writeLe64(ByteArrayOutputStream baos, long v) {
        writeLe32(baos, v & 0xFFFFFFFFL);
        writeLe32(baos, (v >>> 32) & 0xFFFFFFFFL);
    }

    private static byte[] rawDeflate(byte[] data) {
        Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        def.setInput(data);
        def.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        while (!def.finished()) {
            int n = def.deflate(buf);
            if (n > 0) out.write(buf, 0, n);
        }
        def.end();
        return out.toByteArray();
    }

    private static long crc32(byte[] data) {
        CRC32 c = new CRC32();
        c.update(data);
        return c.getValue();
    }

    private static void writeLfh(ByteArrayOutputStream out, int versionNeeded, int flags, int method,
                                 long crc, long compSize, long uncompSize, byte[] name, byte[] extra) throws IOException {
        writeLe32(out, 0x04034b50L);
        writeLe16(out, versionNeeded);
        writeLe16(out, flags);
        writeLe16(out, method);
        writeLe16(out, 0);
        writeLe16(out, 0x0021);
        writeLe32(out, crc);
        writeLe32(out, compSize);
        writeLe32(out, uncompSize);
        writeLe16(out, name.length);
        writeLe16(out, extra.length);
        out.write(name);
        out.write(extra);
    }

    private static void writeCd(ByteArrayOutputStream out, int versionNeeded, int flags, int method,
                                long crc, long compSize, long uncompSize, byte[] name, byte[] extra, long lfhOff) throws IOException {
        writeLe32(out, 0x02014b50L);
        writeLe16(out, versionNeeded);
        writeLe16(out, versionNeeded);
        writeLe16(out, flags);
        writeLe16(out, method);
        writeLe16(out, 0);
        writeLe16(out, 0x0021);
        writeLe32(out, crc);
        writeLe32(out, compSize);
        writeLe32(out, uncompSize);
        writeLe16(out, name.length);
        writeLe16(out, extra.length);
        writeLe16(out, 0);
        writeLe16(out, 0);
        writeLe16(out, 0);
        writeLe32(out, 0);
        writeLe32(out, lfhOff);
        out.write(name);
        out.write(extra);
    }

    private static void writeEocd(ByteArrayOutputStream out, int entries, long cdSize, long cdOff) {
        writeLe32(out, 0x06054b50L);
        writeLe16(out, 0);
        writeLe16(out, 0);
        writeLe16(out, entries);
        writeLe16(out, entries);
        writeLe32(out, cdSize);
        writeLe32(out, cdOff);
        writeLe16(out, 0);
    }

    private static byte[] padForMod4(long lfhOff, int nameLen, int targetMod) {
        int baseMod = (int) ((lfhOff + 30L + nameLen) & 3L);
        int padLen = (targetMod - baseMod + 4) & 3;
        return new byte[padLen];
    }

    private static void runBug003Tests(String javaBin, Path packDexJava, Path tmp, File inApk, File dex) throws Exception {
        // 1. Canonical inApk == outApk (direct and non-normalized ./sub/../input.apk) must be rejected without clobbering
        File sameApk = tmp.resolve("bug003_same.apk").toFile();
        Files.copy(inApk.toPath(), sameApk.toPath(), StandardCopyOption.REPLACE_EXISTING);
        String origSha = sha256Hex(Files.readAllBytes(sameApk.toPath()));
        long origLen = sameApk.length();

        RunRes rSame = runPackDex(javaBin, packDexJava, "UTC", "1704067200", sameApk.getPath(), dex.getPath(), sameApk.getPath());
        check("[BUG-003] reject identical inApk == outApk",
            rSame.exitCode != 0 && !rSame.stderr.trim().isEmpty(),
            "rc=" + rSame.exitCode + " err=" + rSame.stderr);
        check("[BUG-003] inApk untouched on identical path",
            sameApk.length() == origLen && origSha.equals(sha256Hex(Files.readAllBytes(sameApk.toPath()))),
            "len=" + sameApk.length() + " origLen=" + origLen);

        Path subDir = tmp.resolve("sub_norm");
        Files.createDirectories(subDir);
        String nonNormOut = subDir.resolve("..").resolve("bug003_same.apk").toString();
        RunRes rNonNorm = runPackDex(javaBin, packDexJava, "UTC", "1704067200", sameApk.getPath(), dex.getPath(), nonNormOut);
        check("[BUG-003] reject non-normalized equivalent inApk == outApk",
            rNonNorm.exitCode != 0 && origSha.equals(sha256Hex(Files.readAllBytes(sameApk.toPath()))),
            "rc=" + rNonNorm.exitCode + " err=" + rNonNorm.stderr);

        // 2. Mid-stream failure (corrupt deflate bytes in 2nd entry) must NOT create/clobber outApk or leave .tmp files
        File badStreamIn = tmp.resolve("bug003_midstream_in.apk").toFile();
        ByteArrayOutputStream zipBaos = new ByteArrayOutputStream();
        byte[] okName = "a_ok.txt".getBytes(StandardCharsets.UTF_8);
        byte[] okData = "hello-valid-entry".getBytes(StandardCharsets.UTF_8);
        long off0 = 0;
        writeLfh(zipBaos, 20, 0, ZipEntry.STORED, crc32(okData), okData.length, okData.length, okName, new byte[0]);
        zipBaos.write(okData);

        byte[] badName = "z_corrupt.txt".getBytes(StandardCharsets.UTF_8);
        byte[] badDeflate = new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x00}; // invalid deflate block type 3
        long off1 = zipBaos.size();
        writeLfh(zipBaos, 20, 0, ZipEntry.DEFLATED, 0x12345678L, badDeflate.length, 64, badName, new byte[0]);
        zipBaos.write(badDeflate);

        long cdOff = zipBaos.size();
        ByteArrayOutputStream cdBaos = new ByteArrayOutputStream();
        writeCd(cdBaos, 20, 0, ZipEntry.STORED, crc32(okData), okData.length, okData.length, okName, new byte[0], off0);
        writeCd(cdBaos, 20, 0, ZipEntry.DEFLATED, 0x12345678L, badDeflate.length, 64, badName, new byte[0], off1);
        byte[] cdBytes = cdBaos.toByteArray();
        zipBaos.write(cdBytes);
        writeEocd(zipBaos, 2, cdBytes.length, cdOff);
        Files.write(badStreamIn.toPath(), zipBaos.toByteArray());

        Path atomicDir = tmp.resolve("bug003_atomic_dir");
        Files.createDirectories(atomicDir);
        File freshOut = atomicDir.resolve("fresh_out.apk").toFile();
        RunRes rMidNew = runPackDex(javaBin, packDexJava, "UTC", "1704067200", badStreamIn.getPath(), dex.getPath(), freshOut.getPath());
        check("[BUG-003] mid-stream failure exits non-zero and does NOT leave truncated outApk",
            rMidNew.exitCode != 0 && !freshOut.exists(),
            "rc=" + rMidNew.exitCode + " exists=" + freshOut.exists() + " len=" + (freshOut.exists() ? freshOut.length() : -1));
        long leftoverTmp;
        try (var s = Files.list(atomicDir)) {
            leftoverTmp = s.count();
        }
        check("[BUG-003] mid-stream failure cleans sibling temp file (0 leftovers)", leftoverTmp == 0, "leftover=" + leftoverTmp);

        File existingOut = atomicDir.resolve("existing_out.apk").toFile();
        byte[] sentinelBytes = "EXISTING_GOOD_APK_SENTINEL".getBytes(StandardCharsets.UTF_8);
        Files.write(existingOut.toPath(), sentinelBytes);
        RunRes rMidExist = runPackDex(javaBin, packDexJava, "UTC", "1704067200", badStreamIn.getPath(), dex.getPath(), existingOut.getPath());
        check("[BUG-003] mid-stream failure preserves pre-existing outApk intact",
            rMidExist.exitCode != 0 && Arrays.equals(sentinelBytes, Files.readAllBytes(existingOut.toPath())),
            "rc=" + rMidExist.exitCode);

        // 3. Exact CLI arity enforcement for --verify and pack modes
        RunRes rVer1 = runPackDex(javaBin, packDexJava, "UTC", null, "--verify");
        check("[BUG-003] --verify with 1 arg exits 2 with usage",
            rVer1.exitCode == 2 && rVer1.stderr.contains("Usage:"),
            "rc=" + rVer1.exitCode + " err=" + rVer1.stderr);

        RunRes rVer3 = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", inApk.getPath(), "extra.apk");
        check("[BUG-003] --verify with 3 args exits 2 with usage (never NoSuchFileException: --verify)",
            rVer3.exitCode == 2 && rVer3.stderr.contains("Usage:") && !rVer3.stderr.contains("NoSuchFileException"),
            "rc=" + rVer3.exitCode + " err=" + rVer3.stderr);

        RunRes rPack4 = runPackDex(javaBin, packDexJava, "UTC", "1704067200", inApk.getPath(), dex.getPath(),
            atomicDir.resolve("pack4.apk").toString(), "extra_arg");
        check("[BUG-003] pack mode with 4 args exits 2 with usage",
            rPack4.exitCode == 2 && rPack4.stderr.contains("Usage:"),
            "rc=" + rPack4.exitCode + " err=" + rPack4.stderr);
    }

    private static void runProto001Tests(String javaBin, Path packDexJava, Path tmp, File dex) throws Exception {
        byte[] validDex = Files.readAllBytes(dex.toPath());
        long validDexCrc = crc32(validDex);
        byte[] dexName = "classes.dex".getBytes(StandardCharsets.UTF_8);

        // 1. Aligned decoy LFH "classes.dex" at offset 0 (unreferenced by CD) masking real unaligned CD-referenced "classes.dex"
        File decoyApk = tmp.resolve("proto001_decoy_lfh.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad0 = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad0);
            out.write(validDex);
            // Put 1-byte filler or unaligned real LFH so real dataOff % 4 != 0
            long realOff = out.size();
            byte[] padUnaligned = padForMod4(realOff, dexName.length, 1);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, padUnaligned);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, padUnaligned, realOff);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(decoyApk.toPath(), out.toByteArray());
        }
        RunRes rDecoy = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", decoyApk.getPath());
        check("[PROTO-001] reject aligned decoy LFH masking unaligned CD classes.dex", rDecoy.exitCode != 0,
            "rc=" + rDecoy.exitCode + " out=" + rDecoy.stdout + " err=" + rDecoy.stderr);

        // 2. Duplicate classes.dex entries in Central Directory (both aligned & STORED)
        File dupCdApk = tmp.resolve("proto001_dup_cd.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long off0 = 0;
            byte[] pad0 = padForMod4(off0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad0);
            out.write(validDex);
            long off1 = out.size();
            byte[] pad1 = padForMod4(off1, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad1);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad0, off0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad1, off1);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(dupCdApk.toPath(), out.toByteArray());
        }
        RunRes rDupCd = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", dupCdApk.getPath());
        check("[PROTO-001] reject duplicate classes.dex entries in Central Directory", rDupCd.exitCode != 0,
            "rc=" + rDupCd.exitCode + " out=" + rDupCd.stdout);

        // 3. 0-byte STORED aligned classes.dex
        File zeroDexApk = tmp.resolve("proto001_zero_dex.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] empty = new byte[0];
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, crc32(empty), 0, 0, dexName, pad);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, crc32(empty), 0, 0, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(zeroDexApk.toPath(), out.toByteArray());
        }
        RunRes rZero = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", zeroDexApk.getPath());
        check("[PROTO-001] reject 0-byte classes.dex", rZero.exitCode != 0, "rc=" + rZero.exitCode + " out=" + rZero.stdout);

        // 4. Non-DEX magic payload (256 bytes, STORED, aligned) and short <112-byte DEX magic payload
        File badMagicApk = tmp.resolve("proto001_bad_magic.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] fake = new byte[256];
            byte[] hdr = "NOTADEX!".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(hdr, 0, fake, 0, hdr.length);
            long c = crc32(fake);
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, c, fake.length, fake.length, dexName, pad);
            out.write(fake);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, c, fake.length, fake.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(badMagicApk.toPath(), out.toByteArray());
        }
        RunRes rMagic = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", badMagicApk.getPath());
        check("[PROTO-001] reject non-DEX magic payload", rMagic.exitCode != 0, "rc=" + rMagic.exitCode + " out=" + rMagic.stdout);

        File shortDexApk = tmp.resolve("proto001_short_dex.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] shortDex = new byte[64];
            System.arraycopy("dex\n039\0".getBytes(StandardCharsets.US_ASCII), 0, shortDex, 0, 8);
            long c = crc32(shortDex);
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, c, shortDex.length, shortDex.length, dexName, pad);
            out.write(shortDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, c, shortDex.length, shortDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(shortDexApk.toPath(), out.toByteArray());
        }
        RunRes rShort = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", shortDexApk.getPath());
        check("[PROTO-001] reject <112-byte classes.dex header", rShort.exitCode != 0, "rc=" + rShort.exitCode + " out=" + rShort.stdout);

        // 5. LFH-vs-CD CRC-32 mismatch
        File crcMismatchApk = tmp.resolve("proto001_crc_mismatch.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc ^ 0x11111111L, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(crcMismatchApk.toPath(), out.toByteArray());
        }
        RunRes rCrc = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", crcMismatchApk.getPath());
        check("[PROTO-001] reject LFH-vs-CD CRC-32 mismatch", rCrc.exitCode != 0, "rc=" + rCrc.exitCode + " out=" + rCrc.stdout);
    }

    private static void runProto002Tests(String javaBin, Path packDexJava, Path tmp, File dex) throws Exception {
        byte[] validDex = Files.readAllBytes(dex.toPath());
        long validDexCrc = crc32(validDex);
        byte[] dexName = "classes.dex".getBytes(StandardCharsets.UTF_8);

        // Vector 1: Valid PKWARE ZIP with preceding bit-3 entry using signature-less 12-byte Data Descriptor
        // whose real CRC-32 is literally 0x08074b50 (golden vector: "proto002-bit3-sigless-gT5T")
        byte[] siglessPayload = "proto002-bit3-sigless-gT5T".getBytes(StandardCharsets.US_ASCII);
        long siglessCrc = crc32(siglessPayload);
        check("[PROTO-002] golden payload CRC-32 equals 0x08074b50", siglessCrc == 0x08074b50L, String.format("0x%08x", siglessCrc));
        byte[] siglessComp = rawDeflate(siglessPayload);

        File siglessApk = tmp.resolve("proto002_sigless_12b_crc_collision.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] n0 = "bit3_sigless.bin".getBytes(StandardCharsets.UTF_8);
            writeLfh(out, 20, 0x0008, ZipEntry.DEFLATED, 0, 0, 0, n0, new byte[0]);
            out.write(siglessComp);
            // 12-byte signature-less Data Descriptor (APPNOTE 4.3.9.3): CRC (0x08074b50) + comp + uncomp
            writeLe32(out, siglessCrc);
            writeLe32(out, siglessComp.length);
            writeLe32(out, siglessPayload.length);

            long dexOff = out.size();
            byte[] pad = padForMod4(dexOff, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);

            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0x0008, ZipEntry.DEFLATED, siglessCrc, siglessComp.length, siglessPayload.length, n0, new byte[0], 0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, dexOff);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(siglessApk.toPath(), out.toByteArray());
        }
        RunRes rSigless = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", siglessApk.getPath());
        check("[PROTO-002] --verify passes on bit-3 12-byte signature-less descriptor with CRC 0x08074b50",
            rSigless.exitCode == 0 && rSigless.stdout.contains("mod4=0"),
            "rc=" + rSigless.exitCode + " out=" + rSigless.stdout + " err=" + rSigless.stderr);

        // Vector 2: Valid PKWARE ZIP with preceding bit-3 entry using 24-byte Zip64 Data Descriptor + CD Zip64 extra 0x0001
        byte[] z64Payload = "proto002-zip64-24byte-descriptor-payload".getBytes(StandardCharsets.US_ASCII);
        long z64Crc = crc32(z64Payload);
        byte[] z64Comp = rawDeflate(z64Payload);

        File zip64Apk = tmp.resolve("proto002_zip64_24b_desc.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] n0 = "bit3_zip64.bin".getBytes(StandardCharsets.UTF_8);
            writeLfh(out, 45, 0x0008, ZipEntry.DEFLATED, 0, 0, 0, n0, new byte[0]);
            out.write(z64Comp);
            // 24-byte Zip64 Data Descriptor (APPNOTE 4.3.9.2): sig + crc(4) + comp(8) + uncomp(8)
            writeLe32(out, 0x08074b50L);
            writeLe32(out, z64Crc);
            writeLe64(out, z64Comp.length);
            writeLe64(out, z64Payload.length);

            long dexOff = out.size();
            byte[] pad = padForMod4(dexOff, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);

            long cdOff = out.size();
            ByteArrayOutputStream z64Extra = new ByteArrayOutputStream();
            writeLe16(z64Extra, 0x0001);
            writeLe16(z64Extra, 16);
            writeLe64(z64Extra, z64Payload.length);
            writeLe64(z64Extra, z64Comp.length);

            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 45, 0x0008, ZipEntry.DEFLATED, z64Crc, 0xFFFFFFFFL, 0xFFFFFFFFL, n0, z64Extra.toByteArray(), 0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, dexOff);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(zip64Apk.toPath(), out.toByteArray());
        }
        RunRes rZ64 = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", zip64Apk.getPath());
        check("[PROTO-002] --verify passes on bit-3 24-byte Zip64 data descriptor",
            rZ64.exitCode == 0 && rZ64.stdout.contains("mod4=0"),
            "rc=" + rZ64.exitCode + " out=" + rZ64.stdout + " err=" + rZ64.stderr);
    }

    private static void writeZip64EocdAndLocator(ByteArrayOutputStream out, long diskNum, long cdStartDisk,
                                                 long entriesOnDisk, long totalEntries, long cdSize, long cdOff,
                                                 long z64StartDisk, long z64Off, long totalDisks) {
        // Zip64 EOCD record (56 bytes: 12-byte header + 44-byte body)
        writeLe32(out, 0x06064b50L);
        writeLe64(out, 44L);
        writeLe16(out, 45);
        writeLe16(out, 45);
        writeLe32(out, diskNum);
        writeLe32(out, cdStartDisk);
        writeLe64(out, entriesOnDisk);
        writeLe64(out, totalEntries);
        writeLe64(out, cdSize);
        writeLe64(out, cdOff);
        // Zip64 EOCD locator (20 bytes)
        writeLe32(out, 0x07064b50L);
        writeLe32(out, z64StartDisk);
        writeLe64(out, z64Off);
        writeLe32(out, totalDisks);
    }

    private static void writeRawEocd(ByteArrayOutputStream out, int diskNum, int cdStartDisk,
                                     int entriesOnDisk, int totalEntries, long cdSize, long cdOff) {
        writeLe32(out, 0x06054b50L);
        writeLe16(out, diskNum);
        writeLe16(out, cdStartDisk);
        writeLe16(out, entriesOnDisk);
        writeLe16(out, totalEntries);
        writeLe32(out, cdSize);
        writeLe32(out, cdOff);
        writeLe16(out, 0);
    }

    private static void runCc7Bug003Tests(String javaBin, Path packDexJava, Path tmp, File inApk, File dex) throws Exception {
        byte[] validDex = Files.readAllBytes(dex.toPath());
        long validDexCrc = crc32(validDex);
        byte[] dexName = "classes.dex".getBytes(StandardCharsets.UTF_8);
        byte[] arscName = "resources.arsc".getBytes(StandardCharsets.UTF_8);
        byte[] arscData = "ARSC_PAYLOAD_0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
        long arscCrc = crc32(arscData);

        // 1. Pack mode rejects 0-byte classes.dex
        File zeroDex = tmp.resolve("cc7_zero.dex").toFile();
        Files.write(zeroDex.toPath(), new byte[0]);
        File outZero = tmp.resolve("cc7_out_zero.apk").toFile();
        RunRes rZero = runPackDex(javaBin, packDexJava, "UTC", "1704067200", inApk.getPath(), zeroDex.getPath(), outZero.getPath());
        check("[CC7-BUG-003] pack mode rejects 0-byte classes.dex",
            rZero.exitCode != 0 && !outZero.exists(),
            "rc=" + rZero.exitCode + " exists=" + outZero.exists());

        // 2. Pack mode rejects 9-byte non-DEX payload
        File tinyBad = tmp.resolve("cc7_tiny_bad.dex").toFile();
        Files.write(tinyBad.toPath(), "NOT_A_DEX".getBytes(StandardCharsets.US_ASCII));
        File outTiny = tmp.resolve("cc7_out_tiny.apk").toFile();
        RunRes rTiny = runPackDex(javaBin, packDexJava, "UTC", "1704067200", inApk.getPath(), tinyBad.getPath(), outTiny.getPath());
        check("[CC7-BUG-003] pack mode rejects 9-byte non-DEX",
            rTiny.exitCode != 0 && !outTiny.exists(),
            "rc=" + rTiny.exitCode + " exists=" + outTiny.exists());

        // 3. Pack mode rejects <112B DEX even with valid dex\n039\0 magic
        File shortDex = tmp.resolve("cc7_short.dex").toFile();
        byte[] shortBytes = new byte[64];
        System.arraycopy("dex\n039\0".getBytes(StandardCharsets.US_ASCII), 0, shortBytes, 0, 8);
        Files.write(shortDex.toPath(), shortBytes);
        File outShort = tmp.resolve("cc7_out_short.apk").toFile();
        RunRes rShort = runPackDex(javaBin, packDexJava, "UTC", "1704067200", inApk.getPath(), shortDex.getPath(), outShort.getPath());
        check("[CC7-BUG-003] pack mode rejects <112B classes.dex",
            rShort.exitCode != 0 && !outShort.exists(),
            "rc=" + rShort.exitCode + " exists=" + outShort.exists());

        // 4. Pack mode rejects >=112B corrupt non-DEX magic
        File badMagicDex = tmp.resolve("cc7_badmagic.dex").toFile();
        byte[] badMagicBytes = new byte[256];
        System.arraycopy("NOTADEX!".getBytes(StandardCharsets.US_ASCII), 0, badMagicBytes, 0, 8);
        Files.write(badMagicDex.toPath(), badMagicBytes);
        File outMagic = tmp.resolve("cc7_out_magic.apk").toFile();
        RunRes rMagic = runPackDex(javaBin, packDexJava, "UTC", "1704067200", inApk.getPath(), badMagicDex.getPath(), outMagic.getPath());
        check("[CC7-BUG-003] pack mode rejects non-DEX magic >=112B",
            rMagic.exitCode != 0 && !outMagic.exists(),
            "rc=" + rMagic.exitCode + " exists=" + outMagic.exists());

        // 5. Pack mode rejects inApk containing secondary classes2.dex
        File multidexIn = tmp.resolve("cc7_multidex_in.apk").toFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(multidexIn))) {
            zos.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zos.write("manifest".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("classes2.dex"));
            zos.write(validDex);
            zos.closeEntry();
        }
        File outMulti = tmp.resolve("cc7_out_multi.apk").toFile();
        RunRes rMulti = runPackDex(javaBin, packDexJava, "UTC", "1704067200", multidexIn.getPath(), dex.getPath(), outMulti.getPath());
        check("[CC7-BUG-003] pack mode rejects secondary classes2.dex in input APK",
            rMulti.exitCode != 0 && !outMulti.exists(),
            "rc=" + rMulti.exitCode + " exists=" + outMulti.exists());

        // 6. Pack mode rejects inApk containing DEFLATED resources.arsc
        File deflatedArscIn = tmp.resolve("cc7_deflated_arsc_in.apk").toFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(deflatedArscIn))) {
            ZipEntry e = new ZipEntry("resources.arsc");
            e.setMethod(ZipEntry.DEFLATED);
            zos.putNextEntry(e);
            zos.write(arscData);
            zos.closeEntry();
        }
        File outDefArsc = tmp.resolve("cc7_out_def_arsc.apk").toFile();
        RunRes rDefArsc = runPackDex(javaBin, packDexJava, "UTC", "1704067200", deflatedArscIn.getPath(), dex.getPath(), outDefArsc.getPath());
        check("[CC7-BUG-003] pack mode rejects DEFLATED resources.arsc in input APK",
            rDefArsc.exitCode != 0 && !outDefArsc.exists(),
            "rc=" + rDefArsc.exitCode + " exists=" + outDefArsc.exists());

        // 7. --verify rejects DEFLATED resources.arsc
        File verifyDefArsc = tmp.resolve("cc7_verify_def_arsc.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] arscComp = rawDeflate(arscData);
            writeLfh(out, 20, 0, ZipEntry.DEFLATED, arscCrc, arscComp.length, arscData.length, arscName, new byte[0]);
            out.write(arscComp);
            long dexOff = out.size();
            byte[] dexPad = padForMod4(dexOff, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, dexPad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.DEFLATED, arscCrc, arscComp.length, arscData.length, arscName, new byte[0], 0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, dexPad, dexOff);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(verifyDefArsc.toPath(), out.toByteArray());
        }
        RunRes rvDefArsc = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", verifyDefArsc.getPath());
        check("[CC7-BUG-003] --verify rejects DEFLATED resources.arsc",
            rvDefArsc.exitCode != 0,
            "rc=" + rvDefArsc.exitCode + " out=" + rvDefArsc.stdout);

        // 8. --verify rejects unaligned STORED resources.arsc
        File verifyUnalignedArsc = tmp.resolve("cc7_verify_unaligned_arsc.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] arscPad = padForMod4(0, arscName.length, 1);
            writeLfh(out, 20, 0, ZipEntry.STORED, arscCrc, arscData.length, arscData.length, arscName, arscPad);
            out.write(arscData);
            long dexOff = out.size();
            byte[] dexPad = padForMod4(dexOff, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, dexPad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, arscCrc, arscData.length, arscData.length, arscName, arscPad, 0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, dexPad, dexOff);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(verifyUnalignedArsc.toPath(), out.toByteArray());
        }
        RunRes rvUnArsc = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", verifyUnalignedArsc.getPath());
        check("[CC7-BUG-003] --verify rejects unaligned STORED resources.arsc",
            rvUnArsc.exitCode != 0,
            "rc=" + rvUnArsc.exitCode + " out=" + rvUnArsc.stdout);

        // 9. --verify accepts valid STORED 4-byte aligned resources.arsc + classes.dex
        File verifyGoodArsc = tmp.resolve("cc7_verify_good_arsc.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] arscPad = padForMod4(0, arscName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, arscCrc, arscData.length, arscData.length, arscName, arscPad);
            out.write(arscData);
            long dexOff = out.size();
            byte[] dexPad = padForMod4(dexOff, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, dexPad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, arscCrc, arscData.length, arscData.length, arscName, arscPad, 0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, dexPad, dexOff);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(verifyGoodArsc.toPath(), out.toByteArray());
        }
        RunRes rvGoodArsc = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", verifyGoodArsc.getPath());
        check("[CC7-BUG-003] --verify accepts valid STORED mod4=0 resources.arsc + classes.dex",
            rvGoodArsc.exitCode == 0 && rvGoodArsc.stdout.contains("mod4=0"),
            "rc=" + rvGoodArsc.exitCode + " out=" + rvGoodArsc.stdout + " err=" + rvGoodArsc.stderr);
    }

    private static void runCc7Proto001Tests(String javaBin, Path packDexJava, Path tmp, File dex) throws Exception {
        byte[] validDex = Files.readAllBytes(dex.toPath());
        long validDexCrc = crc32(validDex);
        byte[] dexName = "classes.dex".getBytes(StandardCharsets.UTF_8);

        // 1. Valid single-disk Zip64 archive with 0xFFFF/0xFFFFFFFF EOCD sentinels MUST PASS
        File validZ64 = tmp.resolve("cc7_proto001_valid_single_disk_z64.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            long z64Off = out.size();
            writeZip64EocdAndLocator(out, 0, 0, 1, 1, cdBytes.length, cdOff, 0, z64Off, 1);
            writeRawEocd(out, 0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF, 0xFFFFFFFFL, 0xFFFFFFFFL);
            Files.write(validZ64.toPath(), out.toByteArray());
        }
        RunRes rValidZ64 = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", validZ64.getPath());
        check("[CC7-PROTO-001] accept valid single-disk Zip64 with EOCD 0xFFFF sentinels",
            rValidZ64.exitCode == 0 && rValidZ64.stdout.contains("mod4=0"),
            "rc=" + rValidZ64.exitCode + " out=" + rValidZ64.stdout + " err=" + rValidZ64.stderr);

        // 2. Multi-disk Zip64 (Z64 disk=2, totalDisks=3) MUST FAIL
        File multiDiskZ64 = tmp.resolve("cc7_proto001_multidisk_z64.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            long z64Off = out.size();
            writeZip64EocdAndLocator(out, 2, 0, 1, 1, cdBytes.length, cdOff, 0, z64Off, 3);
            writeRawEocd(out, 0, 0, 1, 1, cdBytes.length, cdOff);
            Files.write(multiDiskZ64.toPath(), out.toByteArray());
        }
        RunRes rMultiDisk = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", multiDiskZ64.getPath());
        check("[CC7-PROTO-001] reject multi-disk Zip64 (disk=2, totalDisks=3)",
            rMultiDisk.exitCode != 0,
            "rc=" + rMultiDisk.exitCode + " out=" + rMultiDisk.stdout);

        // 3. Inconsistent entriesOnThisDisk=99 != totalEntries=1 MUST FAIL
        File badEntriesDisk = tmp.resolve("cc7_proto001_entries_mismatch.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeRawEocd(out, 0, 0, 99, 1, cdBytes.length, cdOff);
            Files.write(badEntriesDisk.toPath(), out.toByteArray());
        }
        RunRes rEntDisk = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", badEntriesDisk.getPath());
        check("[CC7-PROTO-001] reject entriesOnThisDisk != totalEntries",
            rEntDisk.exitCode != 0,
            "rc=" + rEntDisk.exitCode + " out=" + rEntDisk.stdout);

        // 4. Overlapping CD and Zip64 EOCD (cdEnd > z64Off) MUST FAIL
        File overlapZ64 = tmp.resolve("cc7_proto001_cd_overlaps_z64.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long z64Off = out.size();
            // Place Zip64 EOCD before CD so cdEnd > z64Off
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            long fakeCdOff = z64Off + 56L;
            // Write Z64 EOCD record, then CD, then Z64 locator + EOCD
            writeLe32(out, 0x06064b50L);
            writeLe64(out, 44L);
            writeLe16(out, 45);
            writeLe16(out, 45);
            writeLe32(out, 0);
            writeLe32(out, 0);
            writeLe64(out, 1);
            writeLe64(out, 1);
            writeLe64(out, cdBytes.length);
            writeLe64(out, fakeCdOff);
            out.write(cdBytes);
            writeLe32(out, 0x07064b50L);
            writeLe32(out, 0);
            writeLe64(out, z64Off);
            writeLe32(out, 1);
            writeRawEocd(out, 0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF, 0xFFFFFFFFL, 0xFFFFFFFFL);
            Files.write(overlapZ64.toPath(), out.toByteArray());
        }
        RunRes rOvZ64 = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", overlapZ64.getPath());
        check("[CC7-PROTO-001] reject cdEnd > z64Off",
            rOvZ64.exitCode != 0,
            "rc=" + rOvZ64.exitCode + " out=" + rOvZ64.stdout);

        // 5. LFH Zip64 extra 0x0001 with lfhUncomp=256, lfhComp=0xFFFFFFFF, extra=[orig=256, comp=12345] MUST FAIL
        File badLfhCompZ64 = tmp.resolve("cc7_proto001_lfh_z64_corrupt_comp.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream extra = new ByteArrayOutputStream();
            writeLe16(extra, 0x0001);
            writeLe16(extra, 16);
            writeLe64(extra, validDex.length);
            writeLe64(extra, 12345L); // corrupt compressed size!
            // Add 3-byte pad extra (0x9999 len=0? No, raw 3B alignment: 30+11+20=61 -> +3=64 mod4=0)
            extra.write(new byte[]{0, 0, 0});
            byte[] exBytes = extra.toByteArray();
            writeLfh(out, 45, 0, ZipEntry.STORED, validDexCrc, 0xFFFFFFFFL, validDex.length, dexName, exBytes);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, new byte[0], 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(badLfhCompZ64.toPath(), out.toByteArray());
        }
        RunRes rBadLfhComp = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", badLfhCompZ64.getPath());
        check("[CC7-PROTO-001] reject LFH Zip64 extra 0x0001 with corrupt second 8-byte comp size",
            rBadLfhComp.exitCode != 0,
            "rc=" + rBadLfhComp.exitCode + " out=" + rBadLfhComp.stdout);

        // 6. LFH Zip64 extra 0x0001 truncated to 8 bytes (single-size violates APPNOTE 4.5.3) MUST FAIL
        File truncLfhZ64 = tmp.resolve("cc7_proto001_lfh_z64_single_size.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream extra = new ByteArrayOutputStream();
            writeLe16(extra, 0x0001);
            writeLe16(extra, 8);
            writeLe64(extra, validDex.length);
            extra.write(new byte[]{0, 0, 0}); // 30+11+12+3=56 mod4=0
            byte[] exBytes = extra.toByteArray();
            writeLfh(out, 45, 0, ZipEntry.STORED, validDexCrc, 0xFFFFFFFFL, validDex.length, dexName, exBytes);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, new byte[0], 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(truncLfhZ64.toPath(), out.toByteArray());
        }
        RunRes rTruncLfh = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", truncLfhZ64.getPath());
        check("[CC7-PROTO-001] reject single-size 8-byte LFH Zip64 extra 0x0001 (APPNOTE 4.5.3 requires >=16B)",
            rTruncLfh.exitCode != 0,
            "rc=" + rTruncLfh.exitCode + " out=" + rTruncLfh.stdout);

        // 7. Valid dual-size 16-byte LFH Zip64 extra 0x0001 MUST PASS
        File goodLfhZ64 = tmp.resolve("cc7_proto001_lfh_z64_valid.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream extra = new ByteArrayOutputStream();
            writeLe16(extra, 0x0001);
            writeLe16(extra, 16);
            writeLe64(extra, validDex.length);
            writeLe64(extra, validDex.length);
            extra.write(new byte[]{0, 0, 0}); // 30+11+20+3=64 mod4=0
            byte[] exBytes = extra.toByteArray();
            writeLfh(out, 45, 0, ZipEntry.STORED, validDexCrc, 0xFFFFFFFFL, 0xFFFFFFFFL, dexName, exBytes);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 45, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, new byte[0], 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(goodLfhZ64.toPath(), out.toByteArray());
        }
        RunRes rGoodLfh = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", goodLfhZ64.getPath());
        check("[CC7-PROTO-001] accept valid dual-size 16-byte LFH Zip64 extra 0x0001",
            rGoodLfh.exitCode == 0 && rGoodLfh.stdout.contains("mod4=0"),
            "rc=" + rGoodLfh.exitCode + " out=" + rGoodLfh.stdout + " err=" + rGoodLfh.stderr);
    }

    private static void runCc7Proto002Tests(String javaBin, Path packDexJava, Path tmp, File dex) throws Exception {
        byte[] validDex = Files.readAllBytes(dex.toPath());
        long validDexCrc = crc32(validDex);
        byte[] dexName = "classes.dex".getBytes(StandardCharsets.UTF_8);

        // 1. Overlapping CD entry span directly overlapping classes.dex LFH+payload MUST FAIL
        File overlapApk = tmp.resolve("cc7_proto002_overlap_cd.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] aName = "a.bin".getBytes(StandardCharsets.UTF_8);
            // Build inner classes.dex bytes placed inside a.bin's claimed range
            ByteArrayOutputStream inner = new ByteArrayOutputStream();
            byte[] padInner = padForMod4(35, dexName.length, 0);
            writeLfh(inner, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, padInner);
            inner.write(validDex);
            byte[] innerBytes = inner.toByteArray();
            // a.bin LFH is 30 + 5 = 35 bytes -> inner starts at offset 35!
            writeLfh(out, 20, 0, ZipEntry.STORED, crc32(innerBytes), innerBytes.length, innerBytes.length, aName, new byte[0]);
            long dexOff = out.size(); // 35, strictly inside [0, 35 + innerBytes.length)
            out.write(innerBytes);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, crc32(innerBytes), innerBytes.length, innerBytes.length, aName, new byte[0], 0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, padInner, dexOff);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(overlapApk.toPath(), out.toByteArray());
        }
        RunRes rOv = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", overlapApk.getPath());
        check("[CC7-PROTO-002] reject overlapping CD entry ranges",
            rOv.exitCode != 0,
            "rc=" + rOv.exitCode + " out=" + rOv.stdout);

        // 2. Smuggled gap between cdEnd and eocdOff (decoy LFH sitting between CD and EOCD) MUST FAIL
        File gapCdEocdApk = tmp.resolve("cc7_proto002_gap_cd_eocd.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            // Unreferenced smuggled gap between cdEnd and eocdOff!
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, new byte[0]);
            out.write(validDex);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(gapCdEocdApk.toPath(), out.toByteArray());
        }
        RunRes rGap = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", gapCdEocdApk.getPath());
        check("[CC7-PROTO-002] reject smuggled gap between cdEnd and eocdOff",
            rGap.exitCode != 0,
            "rc=" + rGap.exitCode + " out=" + rGap.stdout);

        // 3. Encryption bits (0x0001 and 0x0040) on classes.dex MUST FAIL
        for (int encFlag : new int[]{0x0001, 0x0040}) {
            File encApk = tmp.resolve("cc7_proto002_enc_" + encFlag + ".apk").toFile();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, encFlag, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, encFlag, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, 0);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 1, cdBytes.length, cdOff);
            Files.write(encApk.toPath(), out.toByteArray());
            RunRes rEnc = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", encApk.getPath());
            check("[CC7-PROTO-002] reject encryption flag 0x" + Integer.toHexString(encFlag) + " on classes.dex",
                rEnc.exitCode != 0,
                "rc=" + rEnc.exitCode + " out=" + rEnc.stdout);
        }

        // 4. Multidex classes2.dex in CD MUST FAIL
        File multiCdApk = tmp.resolve("cc7_proto002_multidex_cd.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] pad1 = padForMod4(0, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad1);
            out.write(validDex);
            byte[] dex2Name = "classes2.dex".getBytes(StandardCharsets.UTF_8);
            long off2 = out.size();
            byte[] pad2 = padForMod4(off2, dex2Name.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dex2Name, pad2);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad1, 0);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dex2Name, pad2, off2);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 2, cdBytes.length, cdOff);
            Files.write(multiCdApk.toPath(), out.toByteArray());
        }
        RunRes rMultiCd = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", multiCdApk.getPath());
        check("[CC7-PROTO-002] reject multidex classes2.dex in Central Directory",
            rMultiCd.exitCode != 0,
            "rc=" + rMultiCd.exitCode + " out=" + rMultiCd.stdout);

        // 5. Duplicate non-DEX CD entry name (AndroidManifest.xml) MUST FAIL
        File dupNameApk = tmp.resolve("cc7_proto002_dup_non_dex.apk").toFile();
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] mName = "AndroidManifest.xml".getBytes(StandardCharsets.UTF_8);
            byte[] m1 = "manifest-v1".getBytes(StandardCharsets.UTF_8);
            byte[] m2 = "manifest-v2".getBytes(StandardCharsets.UTF_8);
            long off0 = 0;
            writeLfh(out, 20, 0, ZipEntry.STORED, crc32(m1), m1.length, m1.length, mName, new byte[0]);
            out.write(m1);
            long off1 = out.size();
            writeLfh(out, 20, 0, ZipEntry.STORED, crc32(m2), m2.length, m2.length, mName, new byte[0]);
            out.write(m2);
            long offDex = out.size();
            byte[] pad = padForMod4(offDex, dexName.length, 0);
            writeLfh(out, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad);
            out.write(validDex);
            long cdOff = out.size();
            ByteArrayOutputStream cd = new ByteArrayOutputStream();
            writeCd(cd, 20, 0, ZipEntry.STORED, crc32(m1), m1.length, m1.length, mName, new byte[0], off0);
            writeCd(cd, 20, 0, ZipEntry.STORED, crc32(m2), m2.length, m2.length, mName, new byte[0], off1);
            writeCd(cd, 20, 0, ZipEntry.STORED, validDexCrc, validDex.length, validDex.length, dexName, pad, offDex);
            byte[] cdBytes = cd.toByteArray();
            out.write(cdBytes);
            writeEocd(out, 3, cdBytes.length, cdOff);
            Files.write(dupNameApk.toPath(), out.toByteArray());
        }
        RunRes rDupName = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", dupNameApk.getPath());
        check("[CC7-PROTO-002] reject duplicate non-DEX entry names in Central Directory",
            rDupName.exitCode != 0,
            "rc=" + rDupName.exitCode + " out=" + rDupName.stdout);
    }

    private static void check(String name, boolean cond, String detail) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + name + (detail.isEmpty() ? "" : " :: " + detail));
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] dig = md.digest(data);
        StringBuilder sb = new StringBuilder(dig.length * 2);
        for (byte b : dig) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL)
            | ((b[off + 1] & 0xFFL) << 8)
            | ((b[off + 2] & 0xFFL) << 16)
            | ((b[off + 3] & 0xFFL) << 24);
    }

    private static File createSampleInputApk(Path dir) throws Exception {
        File f = dir.resolve("input.apk").toFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(f))) {
            String[] names = new String[]{"z_entry.txt", "AndroidManifest.xml", "a_stored.bin"};
            for (String n : names) {
                byte[] payload = ("payload-" + n + "-1234567890").getBytes(StandardCharsets.UTF_8);
                ZipEntry e = new ZipEntry(n);
                if (n.endsWith(".bin")) {
                    CRC32 crc = new CRC32();
                    crc.update(payload);
                    e.setMethod(ZipEntry.STORED);
                    e.setSize(payload.length);
                    e.setCompressedSize(payload.length);
                    e.setCrc(crc.getValue());
                } else {
                    e.setMethod(ZipEntry.DEFLATED);
                }
                zos.putNextEntry(e);
                zos.write(payload);
                zos.closeEntry();
            }
        }
        return f;
    }

    private static File createSampleDex(Path dir) throws Exception {
        File f = dir.resolve("classes.dex").toFile();
        byte[] dex = new byte[256];
        byte[] hdr = "dex\n039\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(hdr, 0, dex, 0, hdr.length);
        for (int i = hdr.length; i < dex.length; i++) dex[i] = (byte) (i & 0xFF);
        Files.write(f.toPath(), dex);
        return f;
    }

    private static class RunRes {
        final int exitCode;
        final String stdout;
        final String stderr;
        RunRes(int rc, String out, String err) { exitCode = rc; stdout = out; stderr = err; }
    }

    private static RunRes runPackDex(String javaBin, Path packDexJava, String tz, String epochEnv, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        if (tz != null) cmd.add("-Duser.timezone=" + tz);
        cmd.add(packDexJava.toString());
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        if (epochEnv == null) {
            env.remove("SOURCE_DATE_EPOCH");
        } else {
            env.put("SOURCE_DATE_EPOCH", epochEnv);
        }
        Process p = pb.start();
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread tOut = new Thread(() -> {
            try (InputStream is = p.getInputStream()) { is.transferTo(outBuf); } catch (IOException ignored) {}
        });
        Thread tErr = new Thread(() -> {
            try (InputStream is = p.getErrorStream()) { is.transferTo(errBuf); } catch (IOException ignored) {}
        });
        tOut.start();
        tErr.start();
        int rc = p.waitFor();
        tOut.join();
        tErr.join();
        return new RunRes(rc, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    private static void verifyNoExtraFieldsAndDosYear(String tag, File apk, int expectedMinYear, int expectedMaxYear) throws Exception {
        byte[] all = Files.readAllBytes(apk.toPath());
        int pos = 0;
        int localCount = 0;
        boolean foundDex = false;
        while (pos + 30 <= all.length && u32(all, pos) == 0x04034b50L) {
            int flags = u16(all, pos + 6);
            int method = u16(all, pos + 8);
            int dosDate = u16(all, pos + 12);
            long comp = u32(all, pos + 18);
            int nLen = u16(all, pos + 26);
            int eLen = u16(all, pos + 28);
            String name = new String(all, pos + 30, nLen, StandardCharsets.UTF_8);
            int dosYear = 1980 + ((dosDate >> 9) & 0x7F);
            check(tag + " LFH empty extra (" + name + ")", eLen == 0, "eLen=" + eLen);
            check(tag + " LFH DOS year in range (" + name + ")", dosYear >= expectedMinYear && dosYear <= expectedMaxYear, "dosYear=" + dosYear);
            if ("classes.dex".equals(name)) {
                foundDex = true;
                check(tag + " classes.dex STORED LFH", method == ZipEntry.STORED && (flags & 0x08) == 0, "method=" + method + " flags=" + flags);
            }
            long dataOff = pos + 30L + nLen + eLen;
            long nextPos = dataOff + comp;
            if ((flags & 0x08) != 0) {
                try (ZipFile zf = new ZipFile(apk)) {
                    ZipEntry cd = zf.getEntry(name);
                    nextPos = dataOff + cd.getCompressedSize();
                    nextPos += (nextPos + 4 <= all.length && u32(all, (int) nextPos) == 0x08074b50L) ? 16L : 12L;
                }
            }
            pos = (int) nextPos;
            localCount++;
        }
        check(tag + " parsed entries & found classes.dex", localCount >= 4 && foundDex, "localCount=" + localCount);
        int cdCount = 0;
        while (pos + 46 <= all.length && u32(all, pos) == 0x02014b50L) {
            int nLen = u16(all, pos + 28);
            int eLen = u16(all, pos + 30);
            int cLen = u16(all, pos + 32);
            String name = new String(all, pos + 46, nLen, StandardCharsets.UTF_8);
            check(tag + " CD empty extra (" + name + ")", eLen == 0, "cd eLen=" + eLen);
            pos += 46 + nLen + eLen + cLen;
            cdCount++;
        }
        check(tag + " CD entry count matches LFH", cdCount == localCount, "cd=" + cdCount + " lfh=" + localCount);
    }

    public static void main(String[] args) throws Exception {
        String javaBin = Paths.get(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java").toString();
        Path packDexJava = args.length > 0
            ? Paths.get(args[0]).toAbsolutePath()
            : Paths.get("scripts", "build", "PackDex.java").toAbsolutePath();
        if (!Files.isRegularFile(packDexJava)) {
            packDexJava = Paths.get("launcher", "scripts", "build", "PackDex.java").toAbsolutePath();
        }
        check("PackDex.java exists", Files.isRegularFile(packDexJava), packDexJava.toString());

        String filter = null;
        for (int i = 0; i < args.length; i++) {
            if ("--filter".equals(args[i]) && i + 1 < args.length) {
                filter = args[i + 1];
            }
        }
        Path selfTest = Paths.get("test", "PackDexTest.java").toAbsolutePath();
        if (!Files.isRegularFile(selfTest)) {
            selfTest = Paths.get("launcher", "test", "PackDexTest.java").toAbsolutePath();
        }
        if (Files.isRegularFile(selfTest)) {
            System.out.println("TEST_FILE_SHA256=" + sha256Hex(Files.readAllBytes(selfTest)));
        }

        Path tmp = Files.createTempDirectory("packdex_test_");
        try {
            File inApk = createSampleInputApk(tmp);
            File dex = createSampleDex(tmp);
            if ("BUG-003".equals(filter)) {
                runBug003Tests(javaBin, packDexJava, tmp, inApk, dex);
            } else if ("PROTO-001".equals(filter)) {
                runProto001Tests(javaBin, packDexJava, tmp, dex);
            } else if ("PROTO-002".equals(filter)) {
                runProto002Tests(javaBin, packDexJava, tmp, dex);
            } else if ("CC7-BUG-003".equals(filter)) {
                runCc7Bug003Tests(javaBin, packDexJava, tmp, inApk, dex);
            } else if ("CC7-PROTO-001".equals(filter)) {
                runCc7Proto001Tests(javaBin, packDexJava, tmp, dex);
            } else if ("CC7-PROTO-002".equals(filter)) {
                runCc7Proto002Tests(javaBin, packDexJava, tmp, dex);
            } else {
                String[] tzs = new String[]{"UTC", "America/New_York", "Asia/Tokyo"};

            // [PROTO-015] Cross-TZ determinism & empty extra fields for valid DOS boundary epochs
            long[][] validEpochs = new long[][]{
                {315532800L, 1980, 1980},
                {315532801L, 1980, 1980},
                {1704067200L, 2024, 2024},
                {4354819199L, 2107, 2107}
            };
            for (long[] spec : validEpochs) {
                String epStr = Long.toString(spec[0]);
                Set<String> shas = new LinkedHashSet<>();
                for (String tz : tzs) {
                    File out = tmp.resolve("out_" + epStr + "_" + tz.replace('/', '_') + ".apk").toFile();
                    RunRes r = runPackDex(javaBin, packDexJava, tz, epStr, inApk.getPath(), dex.getPath(), out.getPath());
                    check("[PROTO-015] PackDex epoch=" + epStr + " tz=" + tz + " rc=0", r.exitCode == 0 && out.isFile(), "rc=" + r.exitCode + " err=" + r.stderr);
                    if (r.exitCode == 0 && out.isFile()) {
                        shas.add(sha256Hex(Files.readAllBytes(out.toPath())));
                        verifyNoExtraFieldsAndDosYear("[PROTO-015] ep=" + epStr + " tz=" + tz, out, (int) spec[1], (int) spec[2]);
                    }
                }
                check("[PROTO-015] identical SHA-256 across 3 timezones at epoch=" + epStr, shas.size() == 1, "distinct=" + shas.size() + " " + shas);
            }

            // Default (unset SOURCE_DATE_EPOCH) cross-TZ determinism
            Set<String> defaultShas = new LinkedHashSet<>();
            File defaultApk = null;
            for (String tz : tzs) {
                File out = tmp.resolve("out_default_" + tz.replace('/', '_') + ".apk").toFile();
                RunRes r = runPackDex(javaBin, packDexJava, tz, null, inApk.getPath(), dex.getPath(), out.getPath());
                check("[PROTO-015] unset epoch tz=" + tz + " rc=0", r.exitCode == 0 && out.isFile(), "rc=" + r.exitCode + " err=" + r.stderr);
                if (r.exitCode == 0 && out.isFile()) {
                    defaultShas.add(sha256Hex(Files.readAllBytes(out.toPath())));
                    verifyNoExtraFieldsAndDosYear("[PROTO-015] default tz=" + tz, out, 2024, 2024);
                    defaultApk = out;
                }
            }
            check("[PROTO-015] unset epoch identical SHA-256 across 3 TZs", defaultShas.size() == 1, "distinct=" + defaultShas.size());

            // [R1-09][MUT-035] Exact ascending lexicographical ZIP entry order (kills Collections.reverse mutant)
            if (defaultApk != null) {
                List<String> actualNames = new ArrayList<>();
                try (ZipFile zf = new ZipFile(defaultApk)) {
                    Enumeration<? extends ZipEntry> en = zf.entries();
                    while (en.hasMoreElements()) actualNames.add(en.nextElement().getName());
                }
                List<String> expectedOrder = Arrays.asList("AndroidManifest.xml", "a_stored.bin", "z_entry.txt", "classes.dex");
                check("[R1-09][MUT-035] PackDex writes non-dex entries in exact ascending sorted order before classes.dex",
                    expectedOrder.equals(actualNames),
                    "expected=" + expectedOrder + " actual=" + actualNames);
            }

            // [BUG-012] & [BUG-016] Fail fast with clear stderr error and non-zero exit code on invalid/out-of-range SOURCE_DATE_EPOCH
            String[] badEpochs = new String[]{"not-a-number", "-1", "0", "315532799", "4354819200", "1704067200abc", "+1704067200"};
            for (String bad : badEpochs) {
                File out = tmp.resolve("out_bad_" + bad.replaceAll("[^A-Za-z0-9]", "_") + ".apk").toFile();
                RunRes r = runPackDex(javaBin, packDexJava, "UTC", bad, inApk.getPath(), dex.getPath(), out.getPath());
                check("[BUG-012][BUG-016] reject SOURCE_DATE_EPOCH='" + bad + "' non-zero + stderr",
                    r.exitCode != 0 && !r.stderr.trim().isEmpty() && !out.exists(),
                    "rc=" + r.exitCode + " stderr='" + r.stderr.trim() + "' exists=" + out.exists());
            }

            // [BUG-017] PackDex --verify validates STORED mod4=0 classes.dex and rejects deflated / unaligned / missing
            File alignedOk = tmp.resolve("aligned_ok.apk").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(alignedOk))) {
                // Single entry "classes.dex": LFH = 30 + 11 = 41 -> add 3-byte extra padding to make dataOffset = 44 (mod4=0)
                byte[] dexBytes = Files.readAllBytes(dex.toPath());
                CRC32 crc = new CRC32();
                crc.update(dexBytes);
                ZipEntry ze = new ZipEntry("classes.dex");
                ze.setMethod(ZipEntry.STORED);
                ze.setSize(dexBytes.length);
                ze.setCompressedSize(dexBytes.length);
                ze.setCrc(crc.getValue());
                ze.setExtra(new byte[]{0, 0, 0});
                zos.putNextEntry(ze);
                zos.write(dexBytes);
                zos.closeEntry();
            }
            RunRes vOk = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", alignedOk.getPath());
            check("[BUG-017] PackDex --verify passes on STORED mod4=0 classes.dex", vOk.exitCode == 0 && vOk.stdout.contains("mod4=0"), "rc=" + vOk.exitCode + " out=" + vOk.stdout + " err=" + vOk.stderr);

            File unalignedBad = tmp.resolve("unaligned_bad.apk").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(unalignedBad))) {
                // LFH = 30 + 11 = 41 (mod4=1)
                byte[] dexBytes = Files.readAllBytes(dex.toPath());
                CRC32 crc = new CRC32();
                crc.update(dexBytes);
                ZipEntry ze = new ZipEntry("classes.dex");
                ze.setMethod(ZipEntry.STORED);
                ze.setSize(dexBytes.length);
                ze.setCompressedSize(dexBytes.length);
                ze.setCrc(crc.getValue());
                zos.putNextEntry(ze);
                zos.write(dexBytes);
                zos.closeEntry();
            }
            RunRes vUnaligned = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", unalignedBad.getPath());
            check("[BUG-017] PackDex --verify rejects unaligned mod4!=0 classes.dex", vUnaligned.exitCode != 0, "rc=" + vUnaligned.exitCode);

            File deflatedBad = tmp.resolve("deflated_bad.apk").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(deflatedBad))) {
                ZipEntry ze = new ZipEntry("classes.dex");
                ze.setMethod(ZipEntry.DEFLATED);
                zos.putNextEntry(ze);
                zos.write(Files.readAllBytes(dex.toPath()));
                zos.closeEntry();
            }
            RunRes vDeflated = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", deflatedBad.getPath());
            check("[BUG-017] PackDex --verify rejects DEFLATED classes.dex", vDeflated.exitCode != 0, "rc=" + vDeflated.exitCode);

            RunRes vMissing = runPackDex(javaBin, packDexJava, "UTC", null, "--verify", inApk.getPath());
            check("[BUG-017] PackDex --verify rejects APK missing classes.dex", vMissing.exitCode != 0, "rc=" + vMissing.exitCode);

            // Corrupt input APK rejected
            File corruptApk = tmp.resolve("corrupt.apk").toFile();
            Files.write(corruptApk.toPath(), "not-a-zip".getBytes(StandardCharsets.UTF_8));
            File corruptOut = tmp.resolve("corrupt_out.apk").toFile();
            RunRes vCorrupt = runPackDex(javaBin, packDexJava, "UTC", "1704067200", corruptApk.getPath(), dex.getPath(), corruptOut.getPath());
            check("[BUG-017] PackDex rejects corrupt input APK", vCorrupt.exitCode != 0, "rc=" + vCorrupt.exitCode);

                // Wave 4.1A contracts: BUG-003, PROTO-001, PROTO-002
                runBug003Tests(javaBin, packDexJava, tmp, inApk, dex);
                runProto001Tests(javaBin, packDexJava, tmp, dex);
                runProto002Tests(javaBin, packDexJava, tmp, dex);
                // CC7-20261220 hardened PackDex contracts: BUG-003, PROTO-001, PROTO-002
                runCc7Bug003Tests(javaBin, packDexJava, tmp, inApk, dex);
                runCc7Proto001Tests(javaBin, packDexJava, tmp, dex);
                runCc7Proto002Tests(javaBin, packDexJava, tmp, dex);
            }
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
            }
        }

        System.out.println("PackDexTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
