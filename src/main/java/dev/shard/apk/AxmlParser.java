package dev.shard.apk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pure-Java decoder for Android binary XML (AXML) files such as {@code AndroidManifest.xml}
 * inside APK archives.
 *
 * <p>Designed to be resilient against obfuscated or packed manifests: honours dynamic
 * {@code attributeStart} and {@code attributeSize} values, resolves obfuscated empty attribute
 * names via the resource ID map, tolerates out-of-range string pool indices, and ignores
 * unknown chunks and malformed trailing bytes.
 */
public final class AxmlParser {

  public static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

  // ResChunk_header types
  private static final int RES_STRING_POOL_TYPE = 0x0001;
  private static final int RES_XML_TYPE = 0x0003;
  private static final int RES_XML_START_NAMESPACE_TYPE = 0x0100;
  private static final int RES_XML_END_NAMESPACE_TYPE = 0x0101;
  private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
  private static final int RES_XML_END_ELEMENT_TYPE = 0x0103;
  private static final int RES_XML_CDATA_TYPE = 0x0104;
  private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;

  // String pool flags
  private static final int UTF8_FLAG = 0x00000100;

  // Res_value data types
  private static final int TYPE_NULL = 0x00;
  private static final int TYPE_REFERENCE = 0x01;
  private static final int TYPE_ATTRIBUTE = 0x02;
  private static final int TYPE_STRING = 0x03;
  private static final int TYPE_FLOAT = 0x04;
  private static final int TYPE_DIMENSION = 0x05;
  private static final int TYPE_FRACTION = 0x06;
  private static final int TYPE_DYNAMIC_REFERENCE = 0x07;
  private static final int TYPE_DYNAMIC_ATTRIBUTE = 0x08;
  private static final int TYPE_INT_DEC = 0x10;
  private static final int TYPE_INT_HEX = 0x11;
  private static final int TYPE_INT_BOOLEAN = 0x12;
  private static final int TYPE_FIRST_COLOR_INT = 0x1c;
  private static final int TYPE_LAST_COLOR_INT = 0x1f;

  // Complex value decoding constants (matches AOSP TypedValue)
  private static final float MANTISSA_MULT = 1.0f / (1 << 8);
  private static final float[] RADIX_MULTS = {
    1.0f * MANTISSA_MULT,
    1.0f / (1 << 7) * MANTISSA_MULT,
    1.0f / (1 << 15) * MANTISSA_MULT,
    1.0f / (1 << 23) * MANTISSA_MULT
  };
  private static final String[] DIMENSION_UNITS = {"px", "dp", "sp", "pt", "in", "mm"};
  private static final String[] FRACTION_UNITS = {"%", "%p"};

  // Well-known android.R.attr resource IDs used as fallback when obfuscated manifests strip names
  private static final Map<Integer, String> ANDROID_ATTR_NAMES = Map.ofEntries(
      Map.entry(0x01010000, "theme"),
      Map.entry(0x01010001, "label"),
      Map.entry(0x01010002, "icon"),
      Map.entry(0x01010003, "name"),
      Map.entry(0x01010004, "manageSpaceActivity"),
      Map.entry(0x01010006, "permission"),
      Map.entry(0x0101000c, "hasCode"),
      Map.entry(0x0101000e, "enabled"),
      Map.entry(0x0101000f, "debuggable"),
      Map.entry(0x01010010, "exported"),
      Map.entry(0x01010011, "process"),
      Map.entry(0x01010018, "authorities"),
      Map.entry(0x0101001d, "launchMode"),
      Map.entry(0x0101001e, "screenOrientation"),
      Map.entry(0x0101001f, "configChanges"),
      Map.entry(0x01010020, "description"),
      Map.entry(0x01010024, "value"),
      Map.entry(0x01010025, "resource"),
      Map.entry(0x01010026, "mimeType"),
      Map.entry(0x01010027, "scheme"),
      Map.entry(0x01010028, "host"),
      Map.entry(0x01010029, "port"),
      Map.entry(0x0101002a, "path"),
      Map.entry(0x0101002b, "pathPrefix"),
      Map.entry(0x0101002c, "pathPattern"),
      Map.entry(0x01010202, "targetActivity"),
      Map.entry(0x0101020c, "minSdkVersion"),
      Map.entry(0x0101021b, "versionCode"),
      Map.entry(0x0101021c, "versionName"),
      Map.entry(0x0101022b, "windowSoftInputMode"),
      Map.entry(0x01010270, "targetSdkVersion"),
      Map.entry(0x01010280, "allowBackup"),
      Map.entry(0x010102d3, "hardwareAccelerated"),
      Map.entry(0x01010572, "compileSdkVersion")
  );

  private AxmlParser() {}

  /**
   * Decoded XML element node.
   */
  public static final class Element {
    public final String name;
    public final LinkedHashMap<String, String> attrs = new LinkedHashMap<>();
    public final LinkedHashMap<String, Integer> refs = new LinkedHashMap<>();
    public final List<Element> children = new ArrayList<>();

    public Element(String name) {
      this.name = Objects.requireNonNullElse(name, "");
    }

    /** Returns the first direct child element with the given tag name, or {@code null}. */
    public Element child(String name) {
      for (Element child : children) {
        if (child.name.equals(name)) {
          return child;
        }
      }
      return null;
    }

    /** Returns all direct child elements matching the given tag name (never {@code null}). */
    public List<Element> children(String name) {
      List<Element> result = new ArrayList<>();
      for (Element child : children) {
        if (child.name.equals(name)) {
          result.add(child);
        }
      }
      return result;
    }

    /** Returns the decoded attribute value for {@code key}, or {@code null} if absent. */
    public String attr(String key) {
      return attrs.get(key);
    }
  }

  /**
   * Parses an Android binary XML byte array into an {@link Element} tree.
   *
   * @param axml raw bytes of a binary XML file (e.g., {@code AndroidManifest.xml})
   * @return the root {@link Element} (typically {@code <manifest>})
   * @throws IOException if the header is invalid or no root element is found
   */
  public static Element parse(byte[] axml) throws IOException {
    if (axml == null || axml.length < 8) {
      throw new IOException("AXML buffer too short");
    }

    int fileType = u16(axml, 0);
    int fileHeaderSize = u16(axml, 2);
    long fileSize = u32Unsigned(axml, 4);

    if (fileType != RES_XML_TYPE) {
      throw new IOException(String.format("Not an AXML file: expected 0x0003, got 0x%04x", fileType));
    }
    if (fileHeaderSize < 8 || fileHeaderSize > axml.length) {
      throw new IOException("Invalid AXML header size: " + fileHeaderSize);
    }

    int limit = (fileSize >= fileHeaderSize && fileSize <= axml.length)
        ? (int) fileSize
        : axml.length;

    String[] strings = new String[0];
    int[] resourceMap = new int[0];
    Element root = null;
    Deque<Element> stack = new ArrayDeque<>();

    int pos = fileHeaderSize;
    while (pos + 8 <= limit) {
      int chunkType = u16(axml, pos);
      int chunkHeaderSize = u16(axml, pos + 2);
      long chunkSizeUnsigned = u32Unsigned(axml, pos + 4);

      if (chunkSizeUnsigned < 8 || chunkHeaderSize < 8) {
        // Malformed trailing data; stop cleanly.
        break;
      }

      long rawEnd = pos + chunkSizeUnsigned;
      if (rawEnd > limit) {
        // Clamp truncated chunk if we at least have its header, otherwise stop.
        if (pos + chunkHeaderSize > limit) {
          break;
        }
        rawEnd = limit;
      }
      int chunkEnd = (int) rawEnd;

      switch (chunkType) {
        case RES_STRING_POOL_TYPE -> strings = parseStringPool(axml, pos, chunkHeaderSize, chunkEnd);
        case RES_XML_RESOURCE_MAP_TYPE -> resourceMap = parseResourceMap(axml, pos, chunkHeaderSize, chunkEnd);
        case RES_XML_START_NAMESPACE_TYPE, RES_XML_END_NAMESPACE_TYPE, RES_XML_CDATA_TYPE -> {
          // Namespace bindings are resolved directly from each attribute's namespace URI string.
        }
        case RES_XML_START_ELEMENT_TYPE -> {
          Element el = parseStartElement(axml, pos, chunkHeaderSize, chunkEnd, strings, resourceMap);
          if (el != null) {
            if (root == null) {
              root = el;
            } else if (!stack.isEmpty()) {
              stack.peek().children.add(el);
            }
            stack.push(el);
          }
        }
        case RES_XML_END_ELEMENT_TYPE -> {
          if (!stack.isEmpty()) {
            stack.pop();
          }
        }
        default -> {
          // Unknown chunk: skip by chunk size.
        }
      }

      pos = chunkEnd;
    }

    if (root == null) {
      throw new IOException("No root element found in AXML");
    }
    return root;
  }

  /**
   * Serializes a parsed {@link Element} tree back to formatted UTF-8 text XML.
   *
   * @param root     root element (typically {@code <manifest>})
   * @param dropRefs when {@code true}, attributes present in {@link Element#refs} are omitted
   * @return text XML document
   */
  public static String toXml(Element root, boolean dropRefs) {
    StringBuilder sb = new StringBuilder(4096);
    sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
    if (root != null) {
      writeElement(sb, root, 0, true, dropRefs);
    }
    return sb.toString();
  }

  private static void writeElement(
      StringBuilder sb, Element el, int depth, boolean isRoot, boolean dropRefs) {
    indent(sb, depth);
    sb.append('<').append(el.name);
    if (isRoot) {
      sb.append(" xmlns:android=\"").append(ANDROID_NS).append('"');
    }

    for (Map.Entry<String, String> entry : el.attrs.entrySet()) {
      String key = entry.getKey();
      if (dropRefs && el.refs.containsKey(key)) {
        continue;
      }
      // Emit only unprefixed attributes and android:-prefixed attributes.
      int colon = key.indexOf(':');
      if (colon >= 0 && !key.startsWith("android:")) {
        continue;
      }
      sb.append(' ').append(key).append("=\"");
      appendXmlEscaped(sb, entry.getValue());
      sb.append('"');
    }

    if (el.children.isEmpty()) {
      sb.append(" />\n");
    } else {
      sb.append(">\n");
      for (Element child : el.children) {
        writeElement(sb, child, depth + 1, false, dropRefs);
      }
      indent(sb, depth);
      sb.append("</").append(el.name).append(">\n");
    }
  }

  private static void indent(StringBuilder sb, int depth) {
    for (int i = 0; i < depth; i++) {
      sb.append("  ");
    }
  }

  private static void appendXmlEscaped(StringBuilder sb, String value) {
    if (value == null) {
      return;
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '&' -> sb.append("&amp;");
        case '<' -> sb.append("&lt;");
        case '>' -> sb.append("&gt;");
        case '"' -> sb.append("&quot;");
        default -> {
          if (c < 0x20 || c == 0x7F) {
            sb.append("&#x").append(Integer.toHexString(c)).append(';');
          } else {
            sb.append(c);
          }
        }
      }
    }
  }

  private static String[] parseStringPool(byte[] buf, int chunkStart, int headerSize, int chunkEnd) {
    if (chunkStart + 28 > chunkEnd) {
      return new String[0];
    }

    int stringCount = s32(buf, chunkStart + 8);
    // styleCount at chunkStart + 12 (unused)
    int flags = s32(buf, chunkStart + 16);
    int stringsStart = s32(buf, chunkStart + 20);
    boolean isUtf8 = (flags & UTF8_FLAG) != 0;

    if (stringCount <= 0) {
      return new String[0];
    }

    int offsetsStart = chunkStart + headerSize;
    int maxPossibleCount = Math.max(0, (chunkEnd - offsetsStart) / 4);
    int count = Math.min(stringCount, maxPossibleCount);
    int dataStart = chunkStart + stringsStart;

    String[] result = new String[count];
    for (int i = 0; i < count; i++) {
      int relOffset = s32(buf, offsetsStart + i * 4);
      long absOffset = (long) dataStart + (relOffset & 0xFFFFFFFFL);
      if (relOffset < 0 || absOffset < dataStart || absOffset >= chunkEnd) {
        result[i] = "";
        continue;
      }
      int p = (int) absOffset;
      result[i] = isUtf8 ? readUtf8String(buf, p, chunkEnd) : readUtf16String(buf, p, chunkEnd);
    }
    return result;
  }

  private static String readUtf8String(byte[] buf, int p, int limit) {
    if (p >= limit) {
      return "";
    }
    // Skip UTF-16 char length (1 or 2 bytes)
    int first = buf[p++] & 0xFF;
    if ((first & 0x80) != 0) {
      if (p >= limit) {
        return "";
      }
      p++;
    }
    if (p >= limit) {
      return "";
    }
    // Read UTF-8 byte length (1 or 2 bytes)
    int byteLen = buf[p++] & 0xFF;
    if ((byteLen & 0x80) != 0) {
      if (p >= limit) {
        return "";
      }
      int low = buf[p++] & 0xFF;
      byteLen = ((byteLen & 0x7F) << 8) | low;
    }
    int available = Math.max(0, limit - p);
    int len = Math.min(byteLen, available);
    return new String(buf, p, len, StandardCharsets.UTF_8);
  }

  private static String readUtf16String(byte[] buf, int p, int limit) {
    if (p + 2 > limit) {
      return "";
    }
    int charLen = u16(buf, p);
    p += 2;
    if ((charLen & 0x8000) != 0) {
      if (p + 2 > limit) {
        return "";
      }
      int low = u16(buf, p);
      p += 2;
      charLen = ((charLen & 0x7FFF) << 16) | low;
    }
    long byteLenLong = (long) charLen * 2L;
    int available = Math.max(0, limit - p);
    int byteLen = (int) Math.min(byteLenLong, available);
    byteLen &= ~1; // Ensure even byte count for UTF-16LE
    return new String(buf, p, byteLen, StandardCharsets.UTF_16LE);
  }

  private static int[] parseResourceMap(byte[] buf, int chunkStart, int headerSize, int chunkEnd) {
    int bodyStart = chunkStart + headerSize;
    if (bodyStart >= chunkEnd) {
      return new int[0];
    }
    int count = (chunkEnd - bodyStart) / 4;
    int[] ids = new int[count];
    for (int i = 0; i < count; i++) {
      ids[i] = s32(buf, bodyStart + i * 4);
    }
    return ids;
  }

  private static Element parseStartElement(
      byte[] buf, int chunkStart, int headerSize, int chunkEnd, String[] strings, int[] resourceMap) {
    int extStart = chunkStart + headerSize;
    if (extStart + 20 > chunkEnd) {
      return null;
    }

    // ResXMLTree_attrExt: ns(u32), name(u32), attrStart(u16), attrSize(u16), attrCount(u16), ...
    int nameIdx = s32(buf, extStart + 4);
    int attrStart = u16(buf, extStart + 8);
    int attrSize = u16(buf, extStart + 10);
    int attrCount = u16(buf, extStart + 12);

    String tagName = getString(strings, nameIdx);
    Element el = new Element(tagName);

    if (attrCount == 0 || attrSize < 20) {
      return el;
    }

    long attrsBase = (long) extStart + attrStart;
    for (int i = 0; i < attrCount; i++) {
      long aPosLong = attrsBase + (long) i * attrSize;
      if (aPosLong < extStart || aPosLong + 20 > chunkEnd) {
        break;
      }
      int aPos = (int) aPosLong;

      int attrNsIdx = s32(buf, aPos);
      int attrNameIdx = s32(buf, aPos + 4);
      int attrRawValIdx = s32(buf, aPos + 8);
      // Res_value: u16 size at +12, u8 res0 at +14, u8 dataType at +15, u32 data at +16
      int dataType = buf[aPos + 15] & 0xFF;
      int data = s32(buf, aPos + 16);

      String attrName = getString(strings, attrNameIdx);
      int resId = (attrNameIdx >= 0 && attrNameIdx < resourceMap.length) ? resourceMap[attrNameIdx] : 0;
      if (attrName.isEmpty() && resId != 0) {
        attrName = ANDROID_ATTR_NAMES.getOrDefault(resId, String.format("attr_0x%08x", resId));
      }
      if (attrName.isEmpty()) {
        continue;
      }

      String attrNs = getString(strings, attrNsIdx);
      boolean isAndroidNs = ANDROID_NS.equals(attrNs)
          || (attrNs.isEmpty() && (resId & 0xFFFF0000) == 0x01010000);

      String key;
      if (isAndroidNs) {
        key = "android:" + attrName;
      } else if (attrNs.isEmpty()) {
        key = attrName;
      } else {
        // Skip attributes from namespaces other than android and empty namespace.
        continue;
      }

      boolean isRef = dataType == TYPE_REFERENCE
          || dataType == TYPE_DYNAMIC_REFERENCE
          || dataType == TYPE_ATTRIBUTE
          || dataType == TYPE_DYNAMIC_ATTRIBUTE;
      if (isRef) {
        el.refs.put(key, data);
      }

      String value;
      if (attrRawValIdx != -1 && attrRawValIdx >= 0 && attrRawValIdx < strings.length) {
        value = strings[attrRawValIdx];
      } else {
        value = decodeValue(dataType, data, strings);
      }

      el.attrs.put(key, value);
    }

    return el;
  }

  private static String decodeValue(int dataType, int data, String[] strings) {
    if (dataType >= TYPE_FIRST_COLOR_INT && dataType <= TYPE_LAST_COLOR_INT) {
      return String.format("#%08x", data);
    }
    return switch (dataType) {
      case TYPE_NULL -> "";
      case TYPE_REFERENCE, TYPE_DYNAMIC_REFERENCE -> String.format("@0x%08x", data);
      case TYPE_ATTRIBUTE, TYPE_DYNAMIC_ATTRIBUTE -> String.format("?0x%08x", data);
      case TYPE_STRING -> getString(strings, data);
      case TYPE_FLOAT -> Float.toString(Float.intBitsToFloat(data));
      case TYPE_DIMENSION -> decodeComplex(data, DIMENSION_UNITS, 1.0f);
      case TYPE_FRACTION -> decodeComplex(data, FRACTION_UNITS, 100.0f);
      case TYPE_INT_DEC -> Integer.toString(data);
      case TYPE_INT_HEX -> "0x" + Integer.toHexString(data);
      case TYPE_INT_BOOLEAN -> data != 0 ? "true" : "false";
      default -> String.format("0x%08x", data);
    };
  }

  private static String decodeComplex(int data, String[] units, float scale) {
    int radix = (data >> 4) & 0x3;
    float value = (data & 0xFFFFFF00) * RADIX_MULTS[radix] * scale;
    int unitIdx = data & 0xF;
    String unit = (unitIdx >= 0 && unitIdx < units.length) ? units[unitIdx] : "";
    return Float.toString(value) + unit;
  }

  private static String getString(String[] strings, int index) {
    if (index < 0 || index >= strings.length) {
      return "";
    }
    String s = strings[index];
    return s != null ? s : "";
  }

  private static int u16(byte[] buf, int off) {
    return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
  }

  private static int s32(byte[] buf, int off) {
    return (buf[off] & 0xFF)
        | ((buf[off + 1] & 0xFF) << 8)
        | ((buf[off + 2] & 0xFF) << 16)
        | ((buf[off + 3] & 0xFF) << 24);
  }

  private static long u32Unsigned(byte[] buf, int off) {
    return s32(buf, off) & 0xFFFFFFFFL;
  }

  /**
   * Debug entry point: reads {@code AndroidManifest.xml} from an APK path and prints the decoded XML.
   */
  public static void main(String[] args) throws IOException {
    if (args.length < 1) {
      System.err.println("Usage: AxmlParser <path-to-apk>");
      System.exit(1);
    }
    try (ZipFile zip = new ZipFile(args[0])) {
      ZipEntry entry = zip.getEntry("AndroidManifest.xml");
      if (entry == null) {
        System.err.println("AndroidManifest.xml not found in " + args[0]);
        System.exit(1);
      }
      byte[] bytes;
      try (InputStream in = zip.getInputStream(entry)) {
        bytes = in.readAllBytes();
      }
      Element root = parse(bytes);
      System.out.print(toXml(root, false));
    }
  }
}
