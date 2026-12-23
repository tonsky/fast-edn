package fast_edn;

import clojure.lang.Keyword;
import java.util.Arrays;

/**
 * Remembers recently read keyword tokens and the interned Keyword they produced, so a repeated keyword skips
 * new String + new Symbol + Keyword.intern (a ConcurrentHashMap lookup).
 *
 * <p>One table per JVM, shared by all parsers. 2-way set associative: a token's hash selects a set of two
 * slots; slot 1 holds the newer keyword, slot 2 the older one. A slot is empty or holds an Entry.
 *
 * <p>A keyword is stored the second time it misses. The first miss only writes its hash into {@link #seen},
 * so keywords that never repeat allocate nothing and evict nothing.
 *
 * <p>Only keywords that the parser produced from exactly these chars are stored, and invalid tokens throw
 * before they are stored, so a hit needs no validation.
 *
 * <p>No locks: an Entry is immutable with final fields, so a racing reader sees an old, a new or no Entry in
 * a slot, and a hit always compares the full token. A race costs at most a miss.
 */
final class KeywordCache {
  private KeywordCache() {}

  private static final int SLOTS    = 4096;      // power of 2, 2 slots per set
  private static final int SET_MASK = SLOTS - 2; // clears bit 0: index of slot 1 of a set (always even)

  private static final Entry[] slots = new Entry[SLOTS];

  /** Hashes of tokens that missed recently, 2 per set, newest first. A hint: races only delay or hasten a store. */
  private static final int[] seen = new int[SLOTS];

  private static final class Entry {
    final int     hash;
    final char[]  chars;
    final Keyword keyword;

    Entry(int hash, char[] chars, Keyword keyword) {
      this.hash    = hash;
      this.chars   = chars;
      this.keyword = keyword;
    }
  }

  /**
   * Hash of the whole token (same formula as String.hashCode). EdnParser.readKeyword computes it while scanning
   * for the token's end, so on the common path it costs almost nothing; this method is for tokens that span
   * buffers. Every char counts, so keywords that differ in one char rarely share a set (e.g. :col-0123 and
   * :col-0223). Collisions are still fine because a hit compares the whole token.
   */
  static int hash(char[] buf, int start, int end) {
    int h = 0;
    for (int i = start; i < end; ++i) {
      h = 31 * h + buf[i];
    }
    return h;
  }

  private static int set(int h) {
    // Murmur3 fmix32 finalizer: scatters poly31 hashes of similar keywords (e.g. :col-0001, :col-0002)
    h ^= h >>> 16;
    h *= 0x85ebca6b;
    h ^= h >>> 13;
    h *= 0xc2b2ae35;
    h ^= h >>> 16;
    return h & SET_MASK;
  }

  /** The cached Keyword for the token buf[start, end), or null. */
  static Keyword get(int h, char[] buf, int start, int end) {
    int slot1 = set(h);
    Entry e = slots[slot1];
    if (e != null && e.hash == h && charsMatch(e.chars, buf, start, end - start)) {
      return e.keyword;
    }
    e = slots[slot1 + 1];
    if (e != null && e.hash == h && charsMatch(e.chars, buf, start, end - start)) {
      return e.keyword;
    }
    return null;
  }

  /** Called on a miss. First miss of a token: remembers its hash. Second: stores it in slot 1, slot 1 moves to slot 2. */
  static void put(int h, Keyword kw, char[] buf, int start, int end) {
    int slot1 = set(h);
    if (seen[slot1] != h && seen[slot1 + 1] != h) {
      seen[slot1 + 1] = seen[slot1];
      seen[slot1]     = h;
      return;
    }
    slots[slot1 + 1] = slots[slot1];
    slots[slot1]     = new Entry(h, Arrays.copyOfRange(buf, start, end), kw);
  }

  private static boolean charsMatch(char[] chars, char[] buf, int start, int len) {
    if (chars.length != len) {
      return false;
    }
    for (int i = 0; i < len; ++i) {
      if (chars[i] != buf[start + i]) {
        return false;
      }
    }
    return true;
  }
}
