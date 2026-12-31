import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * Deterministic APK packer, AndroidManifest version extractor & ZIP/ZIP64 verifier:
 * - Pins JVM default TimeZone to UTC so ZIP extra fields are never timezone-dependent.
 * - Strictly validates SOURCE_DATE_EPOCH as base-10 integer in DOS ZIP range [315532800..4354819199].
 * - Validates classes.dex (>=112B + dex\nNNN\0 magic), input entry CRC-32 & safe paths, rejects secondary
 *   classes[0-9]+.dex & DEFLATED/case-variant resources.arsc in pack mode, preflight-rejects directory outApk,
 *   and supports deterministic `--notice <file>` packing into META-INF/THIRD_PARTY_NOTICES.txt.
 * - Supports `--manifest-version <AndroidManifest.xml>` using XXE-hardened DOM XML parsing with strict
 *   null-namespace `<manifest>` validation and filename-safe version regex rejecting trailing dots.
 * - Supports `--verify [--require-notice] <apk>` via authoritative EOCD + Zip64 EOCD + Central Directory
 *   parsing compliant with PKWARE APPNOTE §4.3.7/§4.3.12/§4.4.19/§4.5.3: rejects multi-disk CD/Zip64,
 *   full TLV extra-field framing errors, raw filename byte mismatches, invalid UTF-8 / Zip Slip paths,
 *   encryption flags, unsupported compression methods, LFH/CD mismatches, uninflatable/bad-CRC notices,
 *   decoy gap/EOCD-comment LFHs & EOCDs, and DEFLATED/unaligned classes.dex or resources.arsc.
 */
public class PackDex {
    private static final long DEFAULT_EPOCH_SEC = 1704067200L;
    private static final long MIN_DOS_EPOCH_SEC = 315532800L;
    private static final long MIN_JDK_SAFE_DOS_EPOCH_SEC = 315532801L;
    private static final long MAX_DOS_EPOCH_SEC = 4354819199L;
    private static final long MIN_DEX_HEADER_BYTES = 112L;
    private static final long MAX_NOTICE_INFLATE_BYTES = 32L * 1024L * 1024L;
    private static final long SIG_LFH = 0x04034b50L;
    private static final long SIG_CD = 0x02014b50L;
    private static final long SIG_EOCD = 0x06054b50L;
    private static final long SIG_Z64_EOCD = 0x06064b50L;
    private static final long SIG_Z64_LOCATOR = 0x07064b50L;
    private static final int FLAG_ENCRYPTED_MASK = 0x0041;
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final String NOTICE_ENTRY_NAME = "META-INF/THIRD_PARTY_NOTICES.txt";
    private static final Pattern SECONDARY_DEX_RE = Pattern.compile("(?i)^classes[0-9]+\\.dex$");
    private static final Pattern DECOY_SENSITIVE_NAME_RE = Pattern.compile(
        "(?i)^(?:classes[0-9]*\\.dex|resources\\.arsc|androidmanifest\\.xml|meta-inf/third_party_notices\\.txt)$"
    );
    private static final Pattern SAFE_VERSION_RE = Pattern.compile("^[0-9A-Za-z](?:[0-9A-Za-z._-]{0,62}[0-9A-Za-z_-])?$");
    private static final String USAGE =
        "Usage: PackDex <in.apk> <classes.dex> <out.apk> [--notice <file>] | "
        + "PackDex --verify [--require-notice] <apk> | "
        + "PackDex --manifest-version <AndroidManifest.xml>";

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL)
            | ((b[off + 1] & 0xFFL) << 8)
            | ((b[off + 2] & 0xFFL) << 16)
            | ((b[off + 3] & 0xFFL) << 24);
    }

    private static long u64(byte[] b, int off) {
        return u32(b, off) | (u32(b, off + 4) << 32);
    }

    private static final class CdEntry {
        final String name;
        final int flags;
        final int method;
        final long crc;
        final long compSize;
        final long uncompSize;
        final long lfhOffset;
        final long dataOffset;
        final long dataEnd;

        CdEntry(String name, int flags, int method, long crc, long compSize, long uncompSize,
                long lfhOffset, long dataOffset, long dataEnd) {
            this.name = name;
            this.flags = flags;
            this.method = method;
            this.crc = crc;
            this.compSize = compSize;
            this.uncompSize = uncompSize;
            this.lfhOffset = lfhOffset;
            this.dataOffset = dataOffset;
            this.dataEnd = dataEnd;
        }
    }

    private static boolean hasValidDexMagic(byte[] b, int off) {
        if (off < 0 || off > b.length - 8) return false;
        return b[off] == 'd'
            && b[off + 1] == 'e'
            && b[off + 2] == 'x'
            && b[off + 3] == '\n'
            && b[off + 4] >= '0' && b[off + 4] <= '9'
            && b[off + 5] >= '0' && b[off + 5] <= '9'
            && b[off + 6] >= '0' && b[off + 6] <= '9'
            && b[off + 7] == 0;
    }

    private static boolean isSecondaryDexName(String name) {
        if (name == null) return false;
        int slash = name.lastIndexOf('/');
        String base = (slash >= 0) ? name.substring(slash + 1) : name;
        return SECONDARY_DEX_RE.matcher(base).matches();
    }

    private static String decodeStrictUtf8(byte[] raw, String context) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString();
        } catch (CharacterCodingException ex) {
            throw new RuntimeException("Invalid UTF-8 in " + context, ex);
        }
    }

    private static void validateSafeZipEntryName(String name) {
        if (name == null || name.isEmpty()) {
            throw new RuntimeException("Empty ZIP entry name forbidden");
        }
        if (name.startsWith("/") || name.indexOf('\\') >= 0 || name.contains("//")) {
            throw new RuntimeException("Unsafe ZIP entry path forbidden: " + name);
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new RuntimeException("Control character in ZIP entry name forbidden: " + name);
            }
        }
        String check = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        if (check.isEmpty()) {
            throw new RuntimeException("Root-only ZIP entry name forbidden: " + name);
        }
        String[] segs = check.split("/", -1);
        for (String seg : segs) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new RuntimeException("Zip Slip / relative dot segment forbidden in ZIP entry: " + name);
            }
        }
        if (isSecondaryDexName(name)) {
            throw new RuntimeException("Multidex entry forbidden (single-DEX invariant violated): " + name);
        }
        int slash = name.lastIndexOf('/');
        String base = (slash >= 0) ? name.substring(slash + 1) : name;
        if (base.equalsIgnoreCase("classes.dex") && !"classes.dex".equals(name)) {
            throw new RuntimeException("Case-variant or nested classes.dex entry forbidden: " + name);
        }
        if (name.equalsIgnoreCase("resources.arsc") && !"resources.arsc".equals(name)) {
            throw new RuntimeException("Case-variant resources.arsc entry forbidden: " + name);
        }
        if (name.equalsIgnoreCase(NOTICE_ENTRY_NAME) && !NOTICE_ENTRY_NAME.equals(name)) {
            throw new RuntimeException("Case-variant notice entry forbidden: " + name);
        }
    }

    private static String extractManifestVersionName(Path manifestPath) throws Exception {
        if (!Files.isRegularFile(manifestPath)) {
            throw new NoSuchFileException(manifestPath.toString());
        }
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        DocumentBuilder db = dbf.newDocumentBuilder();
        Document doc;
        try (InputStream is = Files.newInputStream(manifestPath)) {
            doc = db.parse(is);
        }
        Element root = doc.getDocumentElement();
        if (root == null || root.getNamespaceURI() != null
            || !"manifest".equals(root.getLocalName()) || !"manifest".equals(root.getTagName())) {
            throw new IllegalArgumentException("Root element in AndroidManifest.xml must be null-namespace <manifest>");
        }
        String ver = root.getAttributeNS(ANDROID_NS, "versionName");
        if (ver == null || ver.isEmpty()) {
            throw new IllegalArgumentException("Missing android:versionName in " + manifestPath);
        }
        if (ver.contains("..") || ver.endsWith(".") || ver.indexOf('/') >= 0 || ver.indexOf('\\') >= 0
            || !SAFE_VERSION_RE.matcher(ver).matches()) {
            throw new IllegalArgumentException("Unsafe android:versionName='" + ver + "' (must match "
                + SAFE_VERSION_RE.pattern() + " with no '..', trailing '.', or path separators)");
        }
        return ver;
    }

    /**
     * Validates full TLV framing of all extra fields in [extraStart, extraStart + extraLen)
     * and resolves Zip64 Extended Information (0x0001) when present.
     * Allows 1..3 trailing 0x00 alignment-padding bytes (emitted by zipalign), rejecting any
     * non-zero trailing orphan bytes or truncated TLV records before or after 0x0001.
     */
    private static long[] resolveZip64Extra(byte[] all, int extraStart, int extraLen,
                                            long uncomp, long comp, long lfhOff, boolean hasLfhOff) {
        if (extraLen < 0 || extraStart < 0 || extraStart > all.length - extraLen) {
            throw new RuntimeException("Out-of-bounds ZIP extra field at offset " + extraStart);
        }
        int end = extraStart + extraLen;
        int p = extraStart;
        long foundZ64 = 0L;
        while (end - p >= 4) {
            // Check if remaining bytes are pure zero-padding (1..3 or 4+ zero bytes from zipalign)
            boolean allZeroRem = true;
            for (int k = p; k < end; k++) {
                if (all[k] != 0) {
                    allZeroRem = false;
                    break;
                }
            }
            if (allZeroRem) {
                p = end;
                break;
            }
            int hdrId = u16(all, p);
            int fieldLen = u16(all, p + 2);
            p += 4;
            if (fieldLen > end - p) {
                throw new RuntimeException("Truncated ZIP extra field (id=0x" + Integer.toHexString(hdrId)
                    + ", len=" + fieldLen + ") at offset " + (p - 4));
            }
            if (hdrId == 0x9901) {
                throw new RuntimeException("WinZip AES encryption extra field (0x9901) forbidden");
            }
            if (hdrId == 0x0001) {
                if (foundZ64 != 0L) {
                    throw new RuntimeException("Duplicate Zip64 extra field (0x0001) at offset " + (p - 4));
                }
                foundZ64 = 1L;
                int q = p;
                int qEnd = p + fieldLen;
                if (!hasLfhOff) {
                    if (fieldLen < 16) {
                        throw new RuntimeException("Invalid LFH Zip64 extra field (0x0001): length=" + fieldLen
                            + " < 16 (APPNOTE §4.5.3 requires both original and compressed 8-byte sizes)");
                    }
                    long z64Uncomp = u64(all, q);
                    long z64Comp = u64(all, q + 8);
                    if (z64Uncomp < 0L || z64Comp < 0L) {
                        throw new RuntimeException("Negative Zip64 LFH size: uncomp=" + z64Uncomp + " comp=" + z64Comp);
                    }
                    if (uncomp == 0xFFFFFFFFL) {
                        uncomp = z64Uncomp;
                    } else if (uncomp != z64Uncomp) {
                        throw new RuntimeException("LFH Zip64 original size mismatch: lfh=" + uncomp + " z64=" + z64Uncomp);
                    }
                    if (comp == 0xFFFFFFFFL) {
                        comp = z64Comp;
                    } else if (comp != z64Comp) {
                        throw new RuntimeException("LFH Zip64 compressed size mismatch: lfh=" + comp + " z64=" + z64Comp);
                    }
                } else {
                    if (uncomp == 0xFFFFFFFFL) {
                        if (qEnd - q < 8) throw new RuntimeException("Truncated Zip64 uncompressed size");
                        uncomp = u64(all, q);
                        q += 8;
                    }
                    if (comp == 0xFFFFFFFFL) {
                        if (qEnd - q < 8) throw new RuntimeException("Truncated Zip64 compressed size");
                        comp = u64(all, q);
                        q += 8;
                    }
                    if (lfhOff == 0xFFFFFFFFL) {
                        if (qEnd - q < 8) throw new RuntimeException("Truncated Zip64 LFH offset");
                        lfhOff = u64(all, q);
                        q += 8;
                    }
                    if (uncomp < 0L || comp < 0L || lfhOff < 0L) {
                        throw new RuntimeException("Negative Zip64 CD field: uncomp=" + uncomp + " comp=" + comp + " lfhOff=" + lfhOff);
                    }
                }
            }
            p += fieldLen;
        }
        for (int k = p; k < end; k++) {
            if (all[k] != 0) {
                throw new RuntimeException("Truncated trailing extra-field header bytes at offset " + p);
            }
        }
        return new long[]{uncomp, comp, lfhOff, foundZ64};
    }

    private static LocalDateTime resolveFixedUtc() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        String env = System.getenv("SOURCE_DATE_EPOCH");
        long epoch = DEFAULT_EPOCH_SEC;
        if (env != null && !env.isEmpty()) {
            if (!env.matches("^[0-9]+$")) {
                throw new IllegalArgumentException(
                    "Invalid SOURCE_DATE_EPOCH='" + env + "' (expected base-10 integer in DOS ZIP range "
                    + MIN_DOS_EPOCH_SEC + ".." + MAX_DOS_EPOCH_SEC + ")");
            }
            long parsed;
            try {
                parsed = Long.parseLong(env);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException(
                    "Out-of-range SOURCE_DATE_EPOCH='" + env + "' (expected "
                    + MIN_DOS_EPOCH_SEC + ".." + MAX_DOS_EPOCH_SEC + ")", ex);
            }
            if (parsed < MIN_DOS_EPOCH_SEC || parsed > MAX_DOS_EPOCH_SEC) {
                throw new IllegalArgumentException(
                    "SOURCE_DATE_EPOCH=" + parsed + " outside DOS ZIP range "
                    + MIN_DOS_EPOCH_SEC + ".." + MAX_DOS_EPOCH_SEC);
            }
            epoch = (parsed == MIN_DOS_EPOCH_SEC) ? MIN_JDK_SAFE_DOS_EPOCH_SEC : parsed;
        }
        return LocalDateTime.ofEpochSecond(epoch, 0, ZoneOffset.UTC);
    }

    private static void verifyNoticePayloadIntegrity(byte[] all, CdEntry notice) throws Exception {
        if (notice == null || notice.uncompSize <= 0L || notice.compSize <= 0L) {
            throw new RuntimeException("Required third-party notice missing or empty in APK: " + NOTICE_ENTRY_NAME);
        }
        if (notice.uncompSize > MAX_NOTICE_INFLATE_BYTES) {
            throw new RuntimeException("Notice uncompressed size exceeds safety ceiling: " + notice.uncompSize);
        }
        int dataOff = (int) notice.dataOffset;
        int compLen = (int) notice.compSize;
        CRC32 crc = new CRC32();
        if (notice.method == ZipEntry.STORED) {
            if (notice.compSize != notice.uncompSize) {
                throw new RuntimeException("STORED notice compSize != uncompSize");
            }
            crc.update(all, dataOff, compLen);
        } else if (notice.method == ZipEntry.DEFLATED) {
            Inflater inf = new Inflater(true);
            try {
                inf.setInput(all, dataOff, compLen);
                byte[] buf = new byte[4096];
                long totalInflated = 0L;
                int zeroSteps = 0;
                while (!inf.finished()) {
                    int n = inf.inflate(buf);
                    if (n > 0) {
                        zeroSteps = 0;
                        totalInflated += n;
                        if (totalInflated > notice.uncompSize || totalInflated > MAX_NOTICE_INFLATE_BYTES) {
                            throw new RuntimeException("Notice inflated length exceeds declared uncompSize");
                        }
                        crc.update(buf, 0, n);
                    } else if (inf.needsDictionary() || inf.needsInput() || ++zeroSteps > 8) {
                        throw new RuntimeException("Truncated or incomplete DEFLATE stream in " + NOTICE_ENTRY_NAME);
                    }
                }
                if (inf.getRemaining() != 0) {
                    throw new RuntimeException("Trailing unconsumed compressed bytes in " + NOTICE_ENTRY_NAME);
                }
                if (totalInflated <= 0L || totalInflated != notice.uncompSize) {
                    throw new RuntimeException("Notice inflated size mismatch: actual=" + totalInflated
                        + " header=" + notice.uncompSize);
                }
            } finally {
                inf.end();
            }
        } else {
            throw new RuntimeException("Unsupported compression method on notice: " + notice.method);
        }
        if (crc.getValue() != notice.crc) {
            throw new RuntimeException("Notice CRC-32 mismatch: actual=" + Long.toHexString(crc.getValue())
                + " header=" + Long.toHexString(notice.crc));
        }
    }

    private static long verifyStoredAlignedEntry(byte[] all, long cdOffset, CdEntry entry, boolean requireDexHeader) {
        if ((entry.flags & FLAG_ENCRYPTED_MASK) != 0) {
            throw new RuntimeException(entry.name + " must not have encryption flags set: flags=0x"
                + Integer.toHexString(entry.flags));
        }
        if (entry.method != ZipEntry.STORED || entry.uncompSize != entry.compSize || (entry.flags & 0x08) != 0) {
            throw new RuntimeException(entry.name + " not STORED without data descriptor: method=" + entry.method
                + " flags=" + entry.flags + " raw=" + entry.uncompSize + " comp=" + entry.compSize);
        }
        long dataOff = entry.dataOffset;
        if (requireDexHeader) {
            if (entry.uncompSize < MIN_DEX_HEADER_BYTES) {
                throw new RuntimeException("classes.dex payload too small: " + entry.uncompSize + " < " + MIN_DEX_HEADER_BYTES);
            }
        } else if (entry.uncompSize <= 0L) {
            throw new RuntimeException(entry.name + " payload is empty");
        }
        if (dataOff < 0 || dataOff > cdOffset || entry.uncompSize > cdOffset - dataOff || entry.uncompSize > all.length - dataOff) {
            throw new RuntimeException(entry.name + " payload out of file bounds: dataOff=" + dataOff + " size=" + entry.uncompSize);
        }
        if (requireDexHeader && !hasValidDexMagic(all, (int) dataOff)) {
            throw new RuntimeException("classes.dex payload missing valid DEX magic header at offset " + dataOff);
        }
        CRC32 actualCrc = new CRC32();
        actualCrc.update(all, (int) dataOff, (int) entry.uncompSize);
        if (actualCrc.getValue() != entry.crc) {
            throw new RuntimeException(entry.name + " payload CRC-32 mismatch: actual=" + Long.toHexString(actualCrc.getValue())
                + " header=" + Long.toHexString(entry.crc));
        }
        System.out.println("  ZIP header: " + entry.name + " method=" + entry.method + " (STORED) raw=" + entry.uncompSize
            + " comp=" + entry.compSize + " dataOffset=" + dataOff + " mod4=" + (dataOff % 4L));
        if ((dataOff % 4L) != 0L) {
            throw new RuntimeException(entry.name + " not 4-byte aligned: dataOff=" + dataOff);
        }
        return dataOff;
    }

    private static void verifyDexZip(File f, boolean requireNotice) throws Exception {
        byte[] all = Files.readAllBytes(f.toPath());
        if (all.length < 22) {
            throw new RuntimeException("Invalid ZIP: file too small (" + all.length + " bytes)");
        }

        // 1. Locate End of Central Directory (EOCD) record from end of file
        int minEocd = Math.max(0, all.length - 22 - 65535);
        int eocdOff = -1;
        for (int off = all.length - 22; off >= minEocd; off--) {
            if (u32(all, off) == SIG_EOCD) {
                int commentLen = u16(all, off + 20);
                if (off + 22 + commentLen == all.length) {
                    eocdOff = off;
                    break;
                }
            }
        }
        if (eocdOff < 0) {
            throw new RuntimeException("Invalid ZIP: End of Central Directory (EOCD) not found");
        }
        checkSpanForDecoySignatures(all, eocdOff + 22L, all.length, -1L, true);

        long diskNum = u16(all, eocdOff + 4);
        long cdStartDisk = u16(all, eocdOff + 6);
        long entriesOnThisDisk = u16(all, eocdOff + 8);
        long totalEntries = u16(all, eocdOff + 10);
        long cdSize = u32(all, eocdOff + 12);
        long cdOffset = u32(all, eocdOff + 16);
        long cdLimit = eocdOff;

        // Optional Zip64 EOCD Locator immediately preceding EOCD (PKWARE APPNOTE §4.3.14-15 & §4.4.19)
        if (eocdOff >= 20 && u32(all, eocdOff - 20) == SIG_Z64_LOCATOR) {
            long z64StartDisk = u32(all, eocdOff - 16);
            long z64Off = u64(all, eocdOff - 12);
            long totalDisks = u32(all, eocdOff - 4);
            if (z64StartDisk != 0L || totalDisks != 1L) {
                throw new RuntimeException("Invalid or multi-disk Zip64 archive rejected (z64StartDisk=" + z64StartDisk
                    + ", totalDisks=" + totalDisks + ")");
            }
            if (z64Off < 0 || eocdOff - 20 < 56 || z64Off > (eocdOff - 20L) - 56L || u32(all, (int) z64Off) != SIG_Z64_EOCD) {
                throw new RuntimeException("Invalid Zip64 EOCD record at offset " + z64Off);
            }
            int z64Int = (int) z64Off;
            long z64RecSize = u64(all, z64Int + 4);
            if (z64RecSize < 44L || z64RecSize > (eocdOff - 20L) - z64Off - 12L) {
                throw new RuntimeException("Invalid Zip64 EOCD record size: " + z64RecSize);
            }
            long z64End = z64Off + 12L + z64RecSize;
            if (z64End != eocdOff - 20L) {
                throw new RuntimeException("Unreferenced gap between Zip64 EOCD end (" + z64End
                    + ") and Zip64 Locator (" + (eocdOff - 20L) + ")");
            }
            long z64DiskNum = u32(all, z64Int + 16);
            long z64CdStartDisk = u32(all, z64Int + 20);
            long z64EntriesOnDisk = u64(all, z64Int + 24);
            long z64TotalEntries = u64(all, z64Int + 32);
            long z64CdSize = u64(all, z64Int + 40);
            long z64CdOffset = u64(all, z64Int + 48);

            if (diskNum == 0xFFFFL) diskNum = z64DiskNum;
            else if (z64DiskNum != diskNum) throw new RuntimeException("Inconsistent EOCD/Zip64 diskNum: " + diskNum + " vs " + z64DiskNum);
            if (cdStartDisk == 0xFFFFL) cdStartDisk = z64CdStartDisk;
            else if (z64CdStartDisk != cdStartDisk) throw new RuntimeException("Inconsistent EOCD/Zip64 cdStartDisk");
            if (entriesOnThisDisk == 0xFFFFL) entriesOnThisDisk = z64EntriesOnDisk;
            else if (z64EntriesOnDisk != entriesOnThisDisk) throw new RuntimeException("Inconsistent EOCD/Zip64 entriesOnThisDisk");
            if (totalEntries == 0xFFFFL) totalEntries = z64TotalEntries;
            else if (z64TotalEntries != totalEntries) throw new RuntimeException("Inconsistent EOCD/Zip64 totalEntries");
            if (cdSize == 0xFFFFFFFFL) cdSize = z64CdSize;
            else if (z64CdSize != cdSize) throw new RuntimeException("Inconsistent EOCD/Zip64 cdSize");
            if (cdOffset == 0xFFFFFFFFL) cdOffset = z64CdOffset;
            else if (z64CdOffset != cdOffset) throw new RuntimeException("Inconsistent EOCD/Zip64 cdOffset");

            if (z64DiskNum != 0L || z64CdStartDisk != 0L || z64EntriesOnDisk != z64TotalEntries) {
                throw new RuntimeException("Multi-disk Zip64 archive rejected (disk=" + z64DiskNum
                    + ", cdStartDisk=" + z64CdStartDisk + ", diskEntries=" + z64EntriesOnDisk
                    + ", totalEntries=" + z64TotalEntries + ")");
            }
            cdLimit = z64Off;
        }

        if (diskNum != 0L || cdStartDisk != 0L) {
            throw new RuntimeException("Multi-disk ZIP archives are not supported (disk=" + diskNum + ", cdStartDisk=" + cdStartDisk + ")");
        }
        if (entriesOnThisDisk != totalEntries) {
            throw new RuntimeException("Multi-disk or inconsistent EOCD entry count: entriesOnThisDisk=" + entriesOnThisDisk
                + " totalEntries=" + totalEntries);
        }
        if (cdOffset < 0 || cdSize < 0 || cdOffset > cdLimit || cdSize > cdLimit - cdOffset) {
            throw new RuntimeException("Invalid Central Directory bounds: offset=" + cdOffset + " size=" + cdSize + " limit=" + cdLimit);
        }

        // 2. Reject any unreferenced gap between cdEnd and eocdOff/z64Off
        long cdEnd = cdOffset + cdSize;
        if (cdEnd != cdLimit) {
            throw new RuntimeException("Unreferenced gap between Central Directory end (" + cdEnd
                + ") and EOCD/Zip64 (" + cdLimit + ")");
        }

        // 3. Parse Central Directory authoritatively (including full TLV extra-field validation on CD and LFH)
        long pos = cdOffset;
        long parsedEntries = 0;
        List<CdEntry> cdEntries = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        CdEntry dexCd = null;
        CdEntry arscCd = null;
        CdEntry noticeCd = null;

        while (pos < cdEnd) {
            if (cdEnd - pos < 46L || u32(all, (int) pos) != SIG_CD) {
                throw new RuntimeException("Invalid Central Directory header at offset " + pos);
            }
            int p = (int) pos;
            int cdFlags = u16(all, p + 8);
            int cdMethod = u16(all, p + 10);
            long cdCrc = u32(all, p + 16);
            long cdComp = u32(all, p + 20);
            long cdUncomp = u32(all, p + 24);
            int nLen = u16(all, p + 28);
            int eLen = u16(all, p + 30);
            int cLen = u16(all, p + 32);
            int cdDiskStart = u16(all, p + 34);
            long cdLfhOff = u32(all, p + 42);

            if (cdDiskStart != 0) {
                throw new RuntimeException("Multi-disk Central Directory entry rejected (diskNumberStart=" + cdDiskStart + ")");
            }
            if ((cdFlags & FLAG_ENCRYPTED_MASK) != 0) {
                throw new RuntimeException("Encrypted ZIP entry forbidden at CD offset " + pos + " (flags=0x" + Integer.toHexString(cdFlags) + ")");
            }
            if (cdMethod != ZipEntry.STORED && cdMethod != ZipEntry.DEFLATED) {
                throw new RuntimeException("Unsupported ZIP compression method " + cdMethod + " at CD offset " + pos);
            }

            long entryLen = 46L + nLen + eLen + cLen;
            if (entryLen > cdEnd - pos) {
                throw new RuntimeException("Truncated Central Directory entry at offset " + pos);
            }
            long nextCd = pos + entryLen;
            byte[] cdNameBytes = Arrays.copyOfRange(all, p + 46, p + 46 + nLen);
            String name = decodeStrictUtf8(cdNameBytes, "CD filename at offset " + pos);
            validateSafeZipEntryName(name);
            if (!seenNames.add(name)) {
                throw new RuntimeException("Duplicate entry in Central Directory: " + name);
            }

            boolean needCdZ64 = (cdUncomp == 0xFFFFFFFFL || cdComp == 0xFFFFFFFFL || cdLfhOff == 0xFFFFFFFFL);
            long[] cdZ64 = resolveZip64Extra(all, p + 46 + nLen, eLen, cdUncomp, cdComp, cdLfhOff, true);
            cdUncomp = cdZ64[0];
            cdComp = cdZ64[1];
            cdLfhOff = cdZ64[2];
            if (needCdZ64 && (cdZ64[3] == 0L || cdUncomp == 0xFFFFFFFFL || cdComp == 0xFFFFFFFFL || cdLfhOff == 0xFFFFFFFFL)) {
                throw new RuntimeException("Missing Zip64 extra field for CD entry: " + name);
            }
            if (cdLfhOff < 0 || cdOffset < 30L || cdLfhOff > cdOffset - 30L) {
                throw new RuntimeException("Out-of-bounds LFH offset " + cdLfhOff + " for entry " + name);
            }
            int lfhInt = (int) cdLfhOff;
            if (u32(all, lfhInt) != SIG_LFH) {
                throw new RuntimeException("Missing LFH signature at CD offset " + cdLfhOff + " for entry " + name);
            }
            int lfhFlags = u16(all, lfhInt + 6);
            int lfhMethod = u16(all, lfhInt + 8);
            long lfhCrc = u32(all, lfhInt + 14);
            long lfhComp = u32(all, lfhInt + 18);
            long lfhUncomp = u32(all, lfhInt + 22);
            int lfhNLen = u16(all, lfhInt + 26);
            int lfhELen = u16(all, lfhInt + 28);
            long lfhHdrLen = 30L + lfhNLen + lfhELen;
            if (lfhHdrLen > cdOffset - cdLfhOff) {
                throw new RuntimeException("LFH header exceeds Central Directory bounds for " + name);
            }
            long entryDataOff = cdLfhOff + lfhHdrLen;
            if (cdComp < 0 || cdComp > cdOffset - entryDataOff) {
                throw new RuntimeException("Entry data exceeds Central Directory bounds for " + name);
            }
            byte[] lfhNameBytes = Arrays.copyOfRange(all, lfhInt + 30, lfhInt + 30 + lfhNLen);
            if (!Arrays.equals(cdNameBytes, lfhNameBytes)) {
                throw new RuntimeException("LFH/CD raw filename byte mismatch at offset " + cdLfhOff + " for " + name);
            }
            if ((lfhFlags & FLAG_ENCRYPTED_MASK) != 0 || lfhFlags != cdFlags || lfhMethod != cdMethod) {
                throw new RuntimeException("LFH/CD flags or method mismatch for " + name
                    + ": lfh(flags=" + lfhFlags + ",method=" + lfhMethod + ") vs cd(flags=" + cdFlags + ",method=" + cdMethod + ")");
            }
            boolean needLfhZ64 = (lfhUncomp == 0xFFFFFFFFL || lfhComp == 0xFFFFFFFFL);
            long[] lfhZ64 = resolveZip64Extra(all, lfhInt + 30 + lfhNLen, lfhELen, lfhUncomp, lfhComp, 0L, false);
            if (needLfhZ64 && lfhZ64[3] == 0L) {
                throw new RuntimeException("Missing LFH Zip64 extra field for " + name);
            }
            lfhUncomp = lfhZ64[0];
            lfhComp = lfhZ64[1];
            if ((cdFlags & 0x08) == 0) {
                if (lfhCrc != cdCrc || lfhComp != cdComp || lfhUncomp != cdUncomp) {
                    throw new RuntimeException(name + " LFH/CD header mismatch: lfh(crc=" + Long.toHexString(lfhCrc)
                        + ",comp=" + lfhComp + ",uncomp=" + lfhUncomp + ") vs cd(crc=" + Long.toHexString(cdCrc)
                        + ",comp=" + cdComp + ",uncomp=" + cdUncomp + ")");
                }
            }

            CdEntry entry = new CdEntry(name, cdFlags, cdMethod, cdCrc, cdComp, cdUncomp, cdLfhOff, entryDataOff, entryDataOff + cdComp);
            cdEntries.add(entry);
            if ("classes.dex".equals(name)) {
                dexCd = entry;
            } else if ("resources.arsc".equals(name)) {
                arscCd = entry;
            } else if (NOTICE_ENTRY_NAME.equals(name)) {
                noticeCd = entry;
            }
            pos = nextCd;
            parsedEntries++;
        }

        if (parsedEntries != totalEntries) {
            throw new RuntimeException("Central Directory entry count mismatch: parsed=" + parsedEntries + " eocd=" + totalEntries);
        }
        if (dexCd == null) {
            throw new RuntimeException("classes.dex missing from Central Directory");
        }
        if (requireNotice) {
            verifyNoticePayloadIntegrity(all, noticeCd);
        }

        // 4. Reject overlapping CD entry spans and unreferenced/decoy LFHs/CDs/EOCDs in gaps
        List<CdEntry> byOffset = new ArrayList<>(cdEntries);
        byOffset.sort(Comparator.comparingLong(e -> e.lfhOffset));
        long cursor = 0;
        for (CdEntry e : byOffset) {
            if (e.lfhOffset < cursor) {
                throw new RuntimeException("Overlapping Central Directory entry '" + e.name
                    + "' at offset " + e.lfhOffset + " < previous entry end " + cursor);
            }
            checkSpanForDecoySignatures(all, cursor, e.lfhOffset, dexCd.lfhOffset, false);
            cursor = e.dataEnd;
        }
        boolean isApkSigBlock = isValidApkSigningBlock(all, cursor, cdOffset);
        checkSpanForDecoySignatures(all, cursor, cdOffset, dexCd.lfhOffset, !isApkSigBlock);

        // 5. Authoritative STORED + 4-byte aligned verification for classes.dex and resources.arsc (if present)
        verifyStoredAlignedEntry(all, cdOffset, dexCd, true);
        if (arscCd != null) {
            verifyStoredAlignedEntry(all, cdOffset, arscCd, false);
        }
    }

    private static boolean isValidApkSigningBlock(byte[] all, long gapStart, long cdOffset) {
        if (cdOffset - gapStart < 32L || cdOffset > all.length) return false;
        byte[] magic = "APK Sig Block 42".getBytes(StandardCharsets.US_ASCII);
        int magicOff = (int) (cdOffset - 16L);
        for (int i = 0; i < 16; i++) {
            if (all[magicOff + i] != magic[i]) return false;
        }
        long sizeFooter = u64(all, (int) (cdOffset - 24L));
        long blockStart = cdOffset - sizeFooter - 8L;
        if (blockStart < gapStart || blockStart + 8L > cdOffset - 24L) return false;
        return u64(all, (int) blockStart) == sizeFooter;
    }

    private static void checkSpanForDecoySignatures(byte[] all, long spanStart, long spanEnd,
                                                    long authDexLfhOff, boolean checkEocdSigs) {
        long start = Math.max(0L, spanStart);
        long end = Math.min((long) all.length, spanEnd);
        for (long p = start; p <= end - 4L; p++) {
            int idx = (int) p;
            long sig = u32(all, idx);
            if (sig == SIG_LFH && p != authDexLfhOff && end - p >= 30L) {
                int nLen = u16(all, idx + 26);
                if (nLen >= 1 && nLen <= 128 && end - p >= 30L + nLen) {
                    String cand = new String(all, idx + 30, nLen, StandardCharsets.ISO_8859_1);
                    if (DECOY_SENSITIVE_NAME_RE.matcher(cand).matches() || isSecondaryDexName(cand)) {
                        throw new RuntimeException("Decoy unreferenced LFH '" + cand + "' detected at offset " + p);
                    }
                }
            } else if (sig == SIG_CD && end - p >= 46L) {
                int nLen = u16(all, idx + 28);
                if (nLen >= 1 && nLen <= 128 && end - p >= 46L + nLen) {
                    String cand = new String(all, idx + 46, nLen, StandardCharsets.ISO_8859_1);
                    if (DECOY_SENSITIVE_NAME_RE.matcher(cand).matches() || isSecondaryDexName(cand)) {
                        throw new RuntimeException("Decoy unreferenced CD '" + cand + "' detected at offset " + p);
                    }
                }
            } else if (checkEocdSigs && (sig == SIG_EOCD || sig == SIG_Z64_EOCD || sig == SIG_Z64_LOCATOR)) {
                throw new RuntimeException("Smuggled EOCD/Zip64 signature 0x" + Long.toHexString(sig) + " detected at offset " + p);
            }
        }
    }

    private static Path resolveCanonicalTarget(Path path) throws IOException {
        Path abs = path.toAbsolutePath().normalize();
        if (Files.exists(abs)) {
            return abs.toRealPath();
        }
        Path parent = abs.getParent();
        if (parent != null && Files.exists(parent)) {
            return parent.toRealPath().resolve(abs.getFileName());
        }
        return abs;
    }

    private static final class EntryPayload {
        final String name;
        final int method;
        final byte[] data;

        EntryPayload(String name, int method, byte[] data) {
            this.name = name;
            this.method = method;
            this.data = data;
        }
    }

    public static void main(String[] args) throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        if (args.length > 0 && "--manifest-version".equals(args[0])) {
            if (args.length != 2) {
                System.err.println(USAGE);
                System.exit(2);
                return;
            }
            try {
                System.out.println(extractManifestVersionName(Paths.get(args[1])));
            } catch (Exception ex) {
                System.err.println("ERROR: " + ex.getMessage());
                System.exit(2);
            }
            return;
        }
        if (args.length > 0 && "--verify".equals(args[0])) {
            boolean requireNotice = false;
            String apkArg;
            if (args.length == 2) {
                apkArg = args[1];
            } else if (args.length == 3 && "--require-notice".equals(args[1])) {
                requireNotice = true;
                apkArg = args[2];
            } else {
                System.err.println(USAGE);
                System.exit(2);
                return;
            }
            verifyDexZip(new File(apkArg), requireNotice);
            return;
        }

        Path noticePath = null;
        if (args.length == 3) {
            // standard pack mode
        } else if (args.length == 5 && "--notice".equals(args[3])) {
            noticePath = Paths.get(args[4]);
        } else {
            System.err.println(USAGE);
            System.exit(2);
            return;
        }

        LocalDateTime fixedUtc;
        try {
            fixedUtc = resolveFixedUtc();
        } catch (IllegalArgumentException ex) {
            System.err.println("ERROR: " + ex.getMessage());
            System.exit(2);
            return;
        }
        Path inPath = Paths.get(args[0]);
        Path dexPath = Paths.get(args[1]);
        Path outAbs = Paths.get(args[2]).toAbsolutePath().normalize();

        if (Files.isDirectory(outAbs, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(outAbs)) {
            System.err.println("ERROR: outApk is an existing directory: " + outAbs);
            System.exit(2);
            return;
        }
        if (!Files.isRegularFile(inPath)) {
            throw new NoSuchFileException(args[0]);
        }
        if (!Files.isRegularFile(dexPath)) {
            throw new NoSuchFileException(args[1]);
        }
        if (noticePath != null && !Files.isRegularFile(noticePath)) {
            throw new NoSuchFileException(noticePath.toString());
        }

        Path inReal = inPath.toRealPath();
        Path dexReal = dexPath.toRealPath();
        Path outCanonical = resolveCanonicalTarget(outAbs);
        if (inReal.equals(outCanonical)) {
            System.err.println("ERROR: inApk and outApk resolve to the same file: " + inReal);
            System.exit(2);
            return;
        }
        if (dexReal.equals(outCanonical)) {
            System.err.println("ERROR: classes.dex and outApk resolve to the same file: " + dexReal);
            System.exit(2);
            return;
        }
        byte[] noticeBytes = null;
        if (noticePath != null) {
            Path noticeReal = noticePath.toRealPath();
            if (noticeReal.equals(outCanonical)) {
                System.err.println("ERROR: notice file and outApk resolve to the same file: " + noticeReal);
                System.exit(2);
                return;
            }
            noticeBytes = Files.readAllBytes(noticeReal);
            if (noticeBytes.length == 0) {
                System.err.println("ERROR: notice file is empty: " + noticeReal);
                System.exit(2);
                return;
            }
        }

        byte[] dexBytes = Files.readAllBytes(dexReal);
        if (dexBytes.length < MIN_DEX_HEADER_BYTES || !hasValidDexMagic(dexBytes, 0)) {
            System.err.println("ERROR: invalid classes.dex (requires >=112 bytes and dex\\nNNN\\0 magic): "
                + dexReal + " (" + dexBytes.length + " bytes)");
            System.exit(2);
            return;
        }
        CRC32 dexCrc = new CRC32();
        dexCrc.update(dexBytes);

        // Read & validate all input APK entries (paths, case-variants, uncompressed size & CRC-32) before staging output
        List<EntryPayload> sortedPayloads = new ArrayList<>();
        Set<String> seenInNames = new HashSet<>();
        try (ZipFile zf = new ZipFile(inReal.toFile())) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                validateSafeZipEntryName(name);
                if (!seenInNames.add(name)) {
                    throw new RuntimeException("Duplicate entry in input APK: " + name);
                }
                if ("classes.dex".equals(name)) {
                    continue;
                }
                if (noticeBytes != null && NOTICE_ENTRY_NAME.equals(name)) {
                    continue;
                }
                if ("resources.arsc".equals(name) && e.getMethod() != ZipEntry.STORED) {
                    throw new RuntimeException("resources.arsc in input APK must be STORED (uncompressed), got method=" + e.getMethod());
                }
                byte[] data;
                try (InputStream is = zf.getInputStream(e)) {
                    data = is.readAllBytes();
                }
                long expectedSize = e.getSize();
                if (expectedSize >= 0L && data.length != expectedSize) {
                    throw new RuntimeException("Input APK entry size mismatch for " + name
                        + ": actual=" + data.length + " header=" + expectedSize);
                }
                long expectedCrc = e.getCrc();
                if (expectedCrc < 0L) {
                    throw new RuntimeException("Input APK entry missing CRC-32 for " + name);
                }
                CRC32 inCrc = new CRC32();
                inCrc.update(data);
                if (inCrc.getValue() != expectedCrc) {
                    throw new RuntimeException("Input APK entry CRC-32 mismatch for " + name
                        + ": actual=" + Long.toHexString(inCrc.getValue()) + " header=" + Long.toHexString(expectedCrc));
                }
                int method = (e.getMethod() == ZipEntry.STORED) ? ZipEntry.STORED : ZipEntry.DEFLATED;
                sortedPayloads.add(new EntryPayload(name, method, data));
            }
        }
        if (noticeBytes != null) {
            sortedPayloads.add(new EntryPayload(NOTICE_ENTRY_NAME, ZipEntry.DEFLATED, noticeBytes));
        }
        sortedPayloads.sort(Comparator.comparing(ep -> ep.name));

        Path outParent = outAbs.getParent();
        if (outParent == null) {
            outParent = Paths.get(".").toAbsolutePath().normalize();
        } else {
            Files.createDirectories(outParent);
        }

        Path tmpFile = Files.createTempFile(outParent, ".packdex-", ".tmp");
        boolean moved = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmpFile.toFile());
                 ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(fos))) {
                for (EntryPayload ep : sortedPayloads) {
                    ZipEntry ne = new ZipEntry(ep.name);
                    ne.setExtra(null);
                    ne.setTimeLocal(fixedUtc);
                    if (ep.method == ZipEntry.STORED) {
                        CRC32 crc = new CRC32();
                        crc.update(ep.data);
                        ne.setMethod(ZipEntry.STORED);
                        ne.setSize(ep.data.length);
                        ne.setCompressedSize(ep.data.length);
                        ne.setCrc(crc.getValue());
                    } else {
                        ne.setMethod(ZipEntry.DEFLATED);
                    }
                    zos.putNextEntry(ne);
                    zos.write(ep.data);
                    zos.closeEntry();
                }

                ZipEntry dexEntry = new ZipEntry("classes.dex");
                dexEntry.setExtra(null);
                dexEntry.setTimeLocal(fixedUtc);
                dexEntry.setMethod(ZipEntry.STORED);
                dexEntry.setSize(dexBytes.length);
                dexEntry.setCompressedSize(dexBytes.length);
                dexEntry.setCrc(dexCrc.getValue());
                zos.putNextEntry(dexEntry);
                zos.write(dexBytes);
                zos.closeEntry();
                zos.finish();
                zos.flush();
                fos.getFD().sync();
            }

            try {
                Files.move(tmpFile, outAbs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmpFile, outAbs, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (IOException ignored) {
                    // Best-effort cleanup of unpromoted temp file
                }
            }
        }
    }
}
