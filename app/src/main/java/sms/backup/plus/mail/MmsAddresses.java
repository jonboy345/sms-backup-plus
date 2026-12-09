package sms.backup.plus.mail;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Encodes the raw rows of an MMS {@code addr} table (or a plain list of thread participants)
 * into a single ASCII mail header value, and back.
 *
 * Format: {@code <type>:<url-encoded address>} entries joined by {@code ", "}. A type of
 * {@code -1} is used for plain address lists that carry no PDU address type.
 *
 * The addresses are stored raw (phone numbers, RCS tokens, e-mail addresses) because the
 * From/To headers of a backup mail are rendered according to the user's address style and
 * cannot be turned back into phone numbers reliably.
 */
public final class MmsAddresses {
    /** PduHeaders.FROM */
    public static final int FROM = 137;
    /** PduHeaders.TO */
    public static final int TO = 151;
    /** PduHeaders.CC */
    public static final int CC = 130;
    /** PduHeaders.BCC */
    public static final int BCC = 129;
    static final int NO_TYPE = -1;

    private static final String UTF_8 = "UTF-8";

    public static final class Entry {
        public final int type;
        public final @NonNull String address;

        public Entry(int type, @NonNull String address) {
            this.type = type;
            this.address = address;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Entry)) return false;
            Entry entry = (Entry) o;
            return type == entry.type && address.equals(entry.address);
        }

        @Override public int hashCode() {
            return 31 * type + address.hashCode();
        }

        @Override public String toString() {
            return type + ":" + address;
        }
    }

    private MmsAddresses() {}

    public static @NonNull String encode(@NonNull Collection<Entry> entries) {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.type).append(':').append(urlEncode(e.address));
        }
        return sb.toString();
    }

    public static @NonNull String encodePlain(@NonNull Collection<String> addresses) {
        List<Entry> entries = new ArrayList<Entry>(addresses.size());
        for (String a : addresses) {
            if (a != null) entries.add(new Entry(NO_TYPE, a));
        }
        return encode(entries);
    }

    public static @NonNull List<Entry> decode(@Nullable String header) {
        if (header == null || header.trim().isEmpty()) return Collections.emptyList();
        List<Entry> entries = new ArrayList<Entry>();
        // mail headers may be folded when long; unfold first
        for (String token : header.replaceAll("\\s*\\r?\\n\\s*", " ").split(",")) {
            token = token.trim();
            if (token.isEmpty()) continue;
            int colon = token.indexOf(':');
            if (colon <= 0) continue;
            try {
                int type = Integer.parseInt(token.substring(0, colon));
                String address = urlDecode(token.substring(colon + 1));
                if (!address.isEmpty()) entries.add(new Entry(type, address));
            } catch (NumberFormatException ignored) {
                // skip malformed entry
            }
        }
        return entries;
    }

    public static @NonNull List<String> decodePlain(@Nullable String header) {
        List<String> addresses = new ArrayList<String>();
        for (Entry e : decode(header)) addresses.add(e.address);
        return addresses;
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, UTF_8);
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, UTF_8);
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
