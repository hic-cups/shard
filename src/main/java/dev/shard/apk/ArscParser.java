package dev.shard.apk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal, fault-tolerant reader for Android binary resource tables ({@code resources.arsc}).
 *
 * <p>Outer-world class (pure Java 21, zero Android dependencies). Parses the global string pool
 * and all package type entries so string resources can be resolved by resource ID, preferring the
 * default (no-qualifier) configuration, then English ({@code "en"}), then any available entry,
 * while following resource reference chains up to a bounded depth.
 */
public final class ArscParser {

    // Chunk types (ResChunk_header.type)
    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_TABLE_TYPE = 0x0002;
    private static final int RES_TABLE_PACKAGE_TYPE = 0x0200;
    private static final int RES_TABLE_TYPE_TYPE = 0x0201;
    private static final int RES_TABLE_TYPE_SPEC_TYPE = 0x0202;

    // ResStringPool_header flags
    private static final int STRING_POOL_UTF8_FLAG = 1 << 8;

    // ResTable_type flags
    private static final int TYPE_FLAG_SPARSE = 0x01;
    private static final int TYPE_FLAG_OFFSET16 = 0x02;

    // ResTable_entry flags
    private static final int ENTRY_FLAG_COMPLEX = 0x0001;
    private static final int ENTRY_FLAG_COMPACT = 0x0008;

    // Res_value data types
    private static final int TYPE_REFERENCE = 0x01;
    private static final int TYPE_STRING = 0x03;

    // Sentinel offsets for missing entries
    private static final long NO_ENTRY_32 = 0xFFFFFFFFL;
    private static final int NO_ENTRY_16 = 0xFFFF;

    // Minimum chunk header sizes
    private static final int CHUNK_HEADER_SIZE = 8;
    private static final int TABLE_HEADER_MIN_SIZE = 12;
    private static final int STRING_POOL_HEADER_MIN_SIZE = 28;
    private static final int PACKAGE_HEADER_MIN_SIZE = 284;
    private static final int PACKAGE_HEADER_WITH_TYPE_ID_OFFSET_SIZE = 288;
    private static final int TYPE_HEADER_MIN_SIZE = 24;

    private static final int MAX_REFERENCE_DEPTH = 8;

    private record ResourceEntry(boolean configIsDefault, String language, int dataType, int data) {}

    private final String[] globalPool;
    private final Map<Integer, List<ResourceEntry>> entries;

    private ArscParser(String[] globalPool, Map<Integer, List<ResourceEntry>> entries) {
        this.globalPool = globalPool;
        this.entries = entries;
    }

    /**
     * Parses raw {@code resources.arsc} bytes into an {@link ArscParser}.
     *
     * @param arsc raw bytes of {@code resources.arsc}
     * @return parsed resource table
     * @throws IOException if the top-level {@code RES_TABLE_TYPE} header is missing or invalid
     */
    public static ArscParser parse(byte[] arsc) throws IOException {
        if (arsc == null || arsc.length < TABLE_HEADER_MIN_SIZE) {
            throw new IOException("Invalid resources.arsc: buffer too short");
        }

        int tableType = u16(arsc, 0);
        int tableHeaderSize = u16(arsc, 2);
        long tableSize = u32Unsigned(arsc, 4);

        if (tableType != RES_TABLE_TYPE) {
            throw new IOException(
                "Invalid resources.arsc: expected RES_TABLE_TYPE (0x0002), got 0x"
                    + Integer.toHexString(tableType));
        }
        if (tableHeaderSize < TABLE_HEADER_MIN_SIZE || tableHeaderSize > arsc.length) {
            throw new IOException("Invalid resources.arsc: bad table headerSize " + tableHeaderSize);
        }
        if (tableSize < tableHeaderSize) {
            throw new IOException("Invalid resources.arsc: bad table size " + tableSize);
        }

        // packageCount at offset 8 is informational; we iterate all valid package chunks present.
        int tableEnd = (int) Math.min(arsc.length, tableSize);

        String[] globalPool = new String[0];
        boolean hasGlobalPool = false;
        Map<Integer, List<ResourceEntry>> entries = new HashMap<>();

        int pos = tableHeaderSize;
        while (pos + CHUNK_HEADER_SIZE <= tableEnd) {
            int chunkType = u16(arsc, pos);
            int chunkHeaderSize = u16(arsc, pos + 2);
            long chunkSize = u32Unsigned(arsc, pos + 4);

            if (chunkSize < CHUNK_HEADER_SIZE || chunkHeaderSize < CHUNK_HEADER_SIZE || chunkHeaderSize > chunkSize) {
                break;
            }
            int chunkEnd = (int) Math.min(tableEnd, pos + chunkSize);
            if (pos + chunkHeaderSize > chunkEnd) {
                pos = chunkEnd;
                continue;
            }

            if (chunkType == RES_STRING_POOL_TYPE) {
                if (!hasGlobalPool) {
                    globalPool = parseStringPool(arsc, pos, chunkHeaderSize, chunkEnd);
                    hasGlobalPool = true;
                }
            } else if (chunkType == RES_TABLE_PACKAGE_TYPE) {
                parsePackage(arsc, pos, chunkHeaderSize, chunkEnd, entries);
            }

            pos = chunkEnd;
        }

        return new ArscParser(globalPool, entries);
    }

    /**
     * Resolves a string resource by its 32-bit Android resource ID ({@code 0xPPTTEEEE}).
     *
     * <p>Selection priority across configurations:
     * <ol>
     *   <li>Default configuration (all qualifier bytes zero)</li>
     *   <li>English language ({@code "en"})</li>
     *   <li>First available configuration</li>
     * </ol>
     * Reference entries ({@code TYPE_REFERENCE}) are followed up to a maximum depth of 8.
     *
     * @param resId Android resource ID
     * @return resolved string, or {@code null} if unknown, non-string, or unresolvable
     */
    public String getString(int resId) {
        int currentId = resId;
        for (int depth = 0; depth <= MAX_REFERENCE_DEPTH; depth++) {
            List<ResourceEntry> candidates = entries.get(currentId);
            if (candidates == null || candidates.isEmpty()) {
                return null;
            }

            ResourceEntry chosen = pickBestCandidate(candidates);
            if (chosen == null) {
                return null;
            }

            if (chosen.dataType == TYPE_STRING) {
                int idx = chosen.data;
                if (idx >= 0 && idx < globalPool.length) {
                    return globalPool[idx];
                }
                return null;
            }

            if (chosen.dataType == TYPE_REFERENCE) {
                int targetId = chosen.data;
                if (targetId == 0) {
                    return null;
                }
                currentId = targetId;
                continue;
            }

            return null;
        }
        return null;
    }

    private static ResourceEntry pickBestCandidate(List<ResourceEntry> candidates) {
        ResourceEntry englishCandidate = null;
        ResourceEntry fallbackCandidate = null;

        for (ResourceEntry entry : candidates) {
            if (entry.configIsDefault) {
                return entry;
            }
            if (englishCandidate == null && "en".equalsIgnoreCase(entry.language)) {
                englishCandidate = entry;
            }
            if (fallbackCandidate == null) {
                fallbackCandidate = entry;
            }
        }

        return englishCandidate != null ? englishCandidate : fallbackCandidate;
    }

    /**
     * Parses a {@code RES_STRING_POOL_TYPE} (0x0001) chunk. Supports both UTF-8 and UTF-16LE
     * encodings; style spans are ignored and plain string values are returned.
     */
    private static String[] parseStringPool(byte[] data, int chunkStart, int headerSize, int chunkEnd) {
        if (headerSize < STRING_POOL_HEADER_MIN_SIZE || chunkStart + STRING_POOL_HEADER_MIN_SIZE > chunkEnd) {
            return new String[0];
        }

        long rawStringCount = u32Unsigned(data, chunkStart + 8);
        // styleCount at +12 and stylesStart at +24 are intentionally skipped (plain strings only).
        int flags = i32(data, chunkStart + 16);
        long stringsStartRel = u32Unsigned(data, chunkStart + 20);
        boolean isUtf8 = (flags & STRING_POOL_UTF8_FLAG) != 0;

        int offsetsStart = chunkStart + headerSize;
        long dataStartL = chunkStart + stringsStartRel;
        if (dataStartL < offsetsStart || dataStartL > chunkEnd) {
            return new String[0];
        }
        int dataStart = (int) dataStartL;

        int maxFitOffsets = Math.max(0, (dataStart - offsetsStart) / 4);
        int stringCount = (int) Math.min(rawStringCount, maxFitOffsets);
        String[] result = new String[stringCount];

        for (int i = 0; i < stringCount; i++) {
            long strRelOffset = u32Unsigned(data, offsetsStart + i * 4);
            long strPosL = dataStartL + strRelOffset;
            if (strPosL < dataStart || strPosL >= chunkEnd) {
                continue;
            }
            int strPos = (int) strPosL;
            result[i] = isUtf8
                ? decodeUtf8String(data, strPos, chunkEnd)
                : decodeUtf16String(data, strPos, chunkEnd);
        }

        return result;
    }

    private static String decodeUtf8String(byte[] data, int pos, int limit) {
        // First length: UTF-16 code unit count (1 or 2 bytes) — skip
        if (pos >= limit) {
            return null;
        }
        int u16Len = data[pos++] & 0xFF;
        if ((u16Len & 0x80) != 0) {
            if (pos >= limit) {
                return null;
            }
            pos++;
        }

        // Second length: UTF-8 byte count (1 or 2 bytes)
        if (pos >= limit) {
            return null;
        }
        int byteLen = data[pos++] & 0xFF;
        if ((byteLen & 0x80) != 0) {
            if (pos >= limit) {
                return null;
            }
            byteLen = ((byteLen & 0x7F) << 8) | (data[pos++] & 0xFF);
        }

        if (byteLen < 0 || pos + byteLen > limit) {
            return null;
        }
        return new String(data, pos, byteLen, StandardCharsets.UTF_8);
    }

    private static String decodeUtf16String(byte[] data, int pos, int limit) {
        if (pos + 2 > limit) {
            return null;
        }
        int charLen = u16(data, pos);
        pos += 2;
        if ((charLen & 0x8000) != 0) {
            if (pos + 2 > limit) {
                return null;
            }
            int low = u16(data, pos);
            pos += 2;
            charLen = ((charLen & 0x7FFF) << 16) | low;
        }

        long byteLenL = (long) charLen * 2L;
        if (charLen < 0 || pos + byteLenL > limit) {
            return null;
        }
        return new String(data, pos, (int) byteLenL, StandardCharsets.UTF_16LE);
    }

    /**
     * Parses a {@code RES_TABLE_PACKAGE_TYPE} (0x0200) chunk and all nested
     * {@code RES_TABLE_TYPE_TYPE} (0x0201) chunks.
     */
    private static void parsePackage(
            byte[] data,
            int pkgStart,
            int pkgHeaderSize,
            int pkgEnd,
            Map<Integer, List<ResourceEntry>> entries) {
        if (pkgHeaderSize < PACKAGE_HEADER_MIN_SIZE || pkgStart + pkgHeaderSize > pkgEnd) {
            return;
        }

        int packageId = i32(data, pkgStart + 8) & 0xFF;
        // Package header layout:
        //   +12..+267 : name (128 UTF-16 chars)
        //   +268      : typeStrings offset
        //   +272      : lastPublicType
        //   +276      : keyStrings offset
        //   +280      : lastPublicKey
        //   +284      : typeIdOffset (present when pkgHeaderSize >= 288)
        if (pkgHeaderSize >= PACKAGE_HEADER_WITH_TYPE_ID_OFFSET_SIZE) {
            // Read for structural completeness; ResTable_type.id already carries the full type ID.
            i32(data, pkgStart + 284);
        }

        int pos = pkgStart + pkgHeaderSize;
        while (pos + CHUNK_HEADER_SIZE <= pkgEnd) {
            int chunkType = u16(data, pos);
            int chunkHeaderSize = u16(data, pos + 2);
            long chunkSize = u32Unsigned(data, pos + 4);

            if (chunkSize < CHUNK_HEADER_SIZE || chunkHeaderSize < CHUNK_HEADER_SIZE || chunkHeaderSize > chunkSize) {
                break;
            }
            int chunkEnd = (int) Math.min(pkgEnd, pos + chunkSize);
            if (pos + chunkHeaderSize > chunkEnd) {
                pos = chunkEnd;
                continue;
            }

            if (chunkType == RES_TABLE_TYPE_TYPE) {
                parseTypeChunk(data, pos, chunkHeaderSize, chunkEnd, packageId, entries);
            } else if (chunkType == RES_TABLE_TYPE_SPEC_TYPE || chunkType == RES_STRING_POOL_TYPE) {
                // Type spec chunks and package-local type/key string pools are skipped.
            }

            pos = chunkEnd;
        }
    }

    /**
     * Parses a {@code RES_TABLE_TYPE_TYPE} (0x0201) chunk, supporting dense 32-bit offsets,
     * 16-bit scaled offsets ({@code FLAG_OFFSET16}), and sparse entry tables ({@code FLAG_SPARSE}),
     * as well as standard and compact ({@code FLAG_COMPACT}) entries.
     */
    private static void parseTypeChunk(
            byte[] data,
            int typeStart,
            int typeHeaderSize,
            int typeEnd,
            int packageId,
            Map<Integer, List<ResourceEntry>> entries) {
        if (typeHeaderSize < TYPE_HEADER_MIN_SIZE || typeStart + typeHeaderSize > typeEnd) {
            return;
        }

        int typeId = data[typeStart + 8] & 0xFF;
        int typeFlags = data[typeStart + 9] & 0xFF;
        // u16 reserved at +10
        long rawEntryCount = u32Unsigned(data, typeStart + 12);
        long entriesStartRel = u32Unsigned(data, typeStart + 16);

        // Parse ResTable_config starting at offset 20
        int configStart = typeStart + 20;
        long configSize = u32Unsigned(data, configStart);
        int configEnd = (int) Math.min(typeStart + typeHeaderSize, configStart + configSize);
        if (configSize < 4 || configEnd < configStart + 4) {
            configEnd = typeStart + typeHeaderSize;
        }

        boolean configIsDefault = true;
        for (int p = configStart + 4; p < configEnd; p++) {
            if (data[p] != 0) {
                configIsDefault = false;
                break;
            }
        }

        String language = "";
        if (!configIsDefault && configStart + 10 <= configEnd) {
            language = decodeLanguage(data[configStart + 8], data[configStart + 9]);
        }

        int offsetsBase = typeStart + typeHeaderSize;
        long entriesBaseL = typeStart + entriesStartRel;
        if (entriesBaseL < offsetsBase || entriesBaseL > typeEnd) {
            return;
        }
        int entriesBase = (int) entriesBaseL;

        boolean isSparse = (typeFlags & TYPE_FLAG_SPARSE) != 0;
        boolean isOffset16 = !isSparse && (typeFlags & TYPE_FLAG_OFFSET16) != 0;

        int offsetStride = isOffset16 ? 2 : 4;
        int maxPossibleEntries = Math.max(0, (entriesBase - offsetsBase) / offsetStride);
        int entryCount = (int) Math.min(rawEntryCount, maxPossibleEntries);

        int idPrefix = (packageId << 24) | (typeId << 16);

        for (int i = 0; i < entryCount; i++) {
            int entryIndex;
            long relEntryOffset;

            if (isSparse) {
                int pairPos = offsetsBase + i * 4;
                entryIndex = u16(data, pairPos);
                int offsetDiv4 = u16(data, pairPos + 2);
                relEntryOffset = (long) offsetDiv4 * 4L;
            } else if (isOffset16) {
                int rawOffset = u16(data, offsetsBase + i * 2);
                if (rawOffset == NO_ENTRY_16) {
                    continue;
                }
                entryIndex = i;
                relEntryOffset = (long) rawOffset * 4L;
            } else {
                long rawOffset = u32Unsigned(data, offsetsBase + i * 4);
                if (rawOffset == NO_ENTRY_32) {
                    continue;
                }
                entryIndex = i;
                relEntryOffset = rawOffset;
            }

            long entryPosL = entriesBaseL + relEntryOffset;
            if (entryPosL < entriesBase || entryPosL + 8 > typeEnd) {
                continue;
            }
            int entryPos = (int) entryPosL;

            int sizeOrKey = u16(data, entryPos);
            int entryFlags = u16(data, entryPos + 2);

            if ((entryFlags & ENTRY_FLAG_COMPLEX) != 0) {
                // Complex (bag/map) entry — skip.
                continue;
            }

            int dataType;
            int valueData;

            if ((entryFlags & ENTRY_FLAG_COMPACT) != 0) {
                // Compact entry: key index is in sizeOrKey, dataType in upper byte of flags,
                // and 32-bit value data immediately follows at entryPos + 4.
                dataType = (entryFlags >>> 8) & 0xFF;
                valueData = i32(data, entryPos + 4);
            } else {
                int entrySize = sizeOrKey;
                if (entrySize < 8) {
                    continue;
                }
                long valPosL = (long) entryPos + entrySize;
                if (valPosL + 8 > typeEnd) {
                    continue;
                }
                int valPos = (int) valPosL;
                // Res_value: u16 size (+0), u8 res0 (+2), u8 dataType (+3), u32 data (+4)
                dataType = data[valPos + 3] & 0xFF;
                valueData = i32(data, valPos + 4);
            }

            int resId = idPrefix | (entryIndex & 0xFFFF);
            entries
                .computeIfAbsent(resId, k -> new ArrayList<>(2))
                .add(new ResourceEntry(configIsDefault, language, dataType, valueData));
        }
    }

    /**
     * Decodes the 2-byte {@code ResTable_config.language} field (either 2-letter ASCII ISO-639-1
     * or packed 3-letter ISO-639-2/3 when the high bit of byte 0 is set).
     */
    private static String decodeLanguage(byte b0, byte b1) {
        if (b0 == 0 && b1 == 0) {
            return "";
        }
        if ((b0 & 0x80) != 0) {
            int first = b1 & 0x1F;
            int second = ((b1 & 0xE0) >>> 5) | ((b0 & 0x03) << 3);
            int third = (b0 & 0x7C) >>> 2;
            return new String(new char[] {
                (char) ('a' + first),
                (char) ('a' + second),
                (char) ('a' + third)
            });
        }
        char c0 = (char) (b0 & 0xFF);
        char c1 = (char) (b1 & 0xFF);
        if (c0 == 0 || c1 == 0) {
            return "";
        }
        return new String(new char[] {c0, c1});
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int i32(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private static long u32Unsigned(byte[] b, int off) {
        return Integer.toUnsignedLong(i32(b, off));
    }
}
