package sms.backup.plus.mail;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.Telephony;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.fsck.k9.mail.Body;
import com.fsck.k9.mail.Message;
import com.fsck.k9.mail.MessagingException;
import com.fsck.k9.mail.Multipart;
import com.fsck.k9.mail.Part;
import com.fsck.k9.mail.internet.MimeHeader;
import com.fsck.k9.mail.internet.MimeUtility;

import org.apache.commons.io.IOUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import sms.backup.plus.MmsConsts;
import sms.backup.plus.utils.ThreadHelper;

import static sms.backup.plus.App.LOCAL_LOGV;
import static sms.backup.plus.App.TAG;

/**
 * Restores an MMS (including images, video, audio and other attachments, and RCS messages that
 * Google Messages mirrors into the telephony provider) from its IMAP backup mail.
 *
 * The app must hold the default SMS role for the provider to accept the writes.
 */
public class MmsRestorer {
    /** PduHeaders.MESSAGE_TYPE_SEND_REQ */
    static final int M_TYPE_SEND_REQ = 128;
    /** PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF */
    static final int M_TYPE_RETRIEVE_CONF = 132;
    /** PduHeaders.MMS_VERSION_1_2 */
    private static final int MMS_VERSION = 0x12;
    /** CharacterSets.UTF_8 (MIBenum) */
    private static final int CHARSET_UTF8 = 106;
    private static final String MULTIPART_RELATED = "application/vnd.wap.multipart.related";
    private static final Uri MMS_URI = Uri.parse("content://mms");

    public static final class Parsed {
        public final int msgBox;
        public final long dateSeconds;
        public final @NonNull List<MmsAddresses.Entry> addresses;
        public final @NonNull Set<String> threadAddresses;
        public final @NonNull ContentValues values;
        public final boolean rcs;

        Parsed(int msgBox, long dateSeconds, @NonNull List<MmsAddresses.Entry> addresses,
               @NonNull Set<String> threadAddresses, @NonNull ContentValues values, boolean rcs) {
            this.msgBox = msgBox;
            this.dateSeconds = dateSeconds;
            this.addresses = addresses;
            this.threadAddresses = threadAddresses;
            this.values = values;
            this.rcs = rcs;
        }
    }

    public static final class Result {
        public final @Nullable Uri uri;
        public final long dateMillis;
        public final boolean rcs;
        public final int attachments;

        public Result(@Nullable Uri uri, long dateMillis, boolean rcs, int attachments) {
            this.uri = uri;
            this.dateMillis = dateMillis;
            this.rcs = rcs;
            this.attachments = attachments;
        }
    }

    private final Context context;
    private final ContentResolver resolver;
    private final boolean markAsRead;

    public MmsRestorer(Context context, ContentResolver resolver, boolean markAsRead) {
        this.context = context;
        this.resolver = resolver;
        this.markAsRead = markAsRead;
    }

    /**
     * @return the restore result, or null if the message was skipped (duplicate, draft/outbox,
     * or no usable addresses)
     */
    public @Nullable Result restore(@NonNull Message message) throws MessagingException, IOException {
        final Parsed parsed = parse(message, markAsRead);
        if (parsed == null) return null;

        final long threadId = getThreadId(parsed.threadAddresses);
        if (threadId <= 0) {
            Log.w(TAG, "could not determine thread for mms");
            return null;
        }
        parsed.values.put(Telephony.BaseMmsColumns.THREAD_ID, threadId);

        if (exists(parsed, threadId)) {
            if (LOCAL_LOGV) Log.d(TAG, "ignoring mms, already exists");
            return null;
        }

        final Uri boxUri = parsed.msgBox == Telephony.BaseMmsColumns.MESSAGE_BOX_SENT ?
                Telephony.Mms.Sent.CONTENT_URI : Telephony.Mms.Inbox.CONTENT_URI;
        final Uri uri = resolver.insert(boxUri, parsed.values);
        if (uri == null) {
            Log.w(TAG, "mms insert returned null");
            return null;
        }
        final long id = ContentUris.parseId(uri);
        final Uri msgUri = ContentUris.withAppendedId(MMS_URI, id);

        try {
            insertAddresses(msgUri, parsed.addresses);
            final int attachments = insertParts(msgUri, message);

            // Re-assert thread and tr_id: some provider versions recompute the thread from the
            // addresses, and tr_id carries the RCS conversation for Google Messages.
            ContentValues fix = new ContentValues();
            fix.put(Telephony.BaseMmsColumns.THREAD_ID, threadId);
            if (parsed.values.containsKey(Telephony.BaseMmsColumns.TRANSACTION_ID)) {
                fix.put(Telephony.BaseMmsColumns.TRANSACTION_ID,
                        parsed.values.getAsString(Telephony.BaseMmsColumns.TRANSACTION_ID));
            }
            resolver.update(msgUri, fix, null, null);

            return new Result(msgUri, parsed.dateSeconds * 1000L, parsed.rcs, attachments);
        } catch (IOException | MessagingException | RuntimeException e) {
            // don't leave a half-restored message behind
            Log.e(TAG, "error restoring mms parts, removing " + msgUri, e);
            resolver.delete(msgUri, null, null);
            throw e;
        }
    }

    /** Turns the backup mail headers into the pdu row, addr rows and thread participants. */
    @VisibleForTesting
    static @Nullable Parsed parse(@NonNull Message message, boolean markAsRead) throws MessagingException {
        final int msgBox = msgBox(message);
        if (msgBox != Telephony.BaseMmsColumns.MESSAGE_BOX_INBOX &&
            msgBox != Telephony.BaseMmsColumns.MESSAGE_BOX_SENT) {
            // never restore into outbox/drafts, it could trigger sending
            return null;
        }

        long dateSeconds = toLong(Headers.get(message, Headers.DATE), -1);
        if (dateSeconds <= 0 && message.getSentDate() != null) {
            dateSeconds = message.getSentDate().getTime() / 1000L;
        }
        if (dateSeconds <= 0) return null;

        final String legacyAddress = Headers.get(message, Headers.ADDRESS);
        List<MmsAddresses.Entry> addresses = MmsAddresses.decode(Headers.get(message, Headers.MMS_ADDRESSES));
        if (addresses.isEmpty() && !TextUtils.isEmpty(legacyAddress)) {
            // backups made before v3 only carry the first raw address
            addresses = new ArrayList<MmsAddresses.Entry>();
            if (msgBox == Telephony.BaseMmsColumns.MESSAGE_BOX_SENT) {
                addresses.add(new MmsAddresses.Entry(MmsAddresses.FROM, MmsConsts.INSERT_ADDRESS_TOKEN));
                addresses.add(new MmsAddresses.Entry(MmsAddresses.TO, legacyAddress));
            } else {
                addresses.add(new MmsAddresses.Entry(MmsAddresses.FROM, legacyAddress));
            }
        }

        final Set<String> threadAddresses = new LinkedHashSet<String>(
                MmsAddresses.decodePlain(Headers.get(message, Headers.THREAD_ADDRESSES)));
        if (threadAddresses.isEmpty()) {
            for (MmsAddresses.Entry e : addresses) {
                if (MmsConsts.INSERT_ADDRESS_TOKEN.equals(e.address)) continue;
                if (e.type == MmsAddresses.FROM || e.type == MmsAddresses.TO ||
                    e.type == MmsAddresses.CC || e.type == MmsAddresses.BCC) {
                    // NB: this may include the user's own number on received group messages;
                    // only legacy backups without the thread header end up here
                    threadAddresses.add(e.address);
                }
            }
            if (addresses.size() > 1 && msgBox == Telephony.BaseMmsColumns.MESSAGE_BOX_INBOX) {
                // received 1:1: the only TO is the user, keep just the sender
                int to = 0;
                for (MmsAddresses.Entry e : addresses) if (e.type == MmsAddresses.TO) to++;
                if (to <= 1) {
                    for (MmsAddresses.Entry e : addresses) {
                        if (e.type == MmsAddresses.TO) threadAddresses.remove(e.address);
                    }
                }
            }
        }
        if (threadAddresses.isEmpty()) return null;

        final ContentValues values = new ContentValues();
        values.put(Telephony.BaseMmsColumns.DATE, dateSeconds);
        final long dateSent = toLong(Headers.get(message, Headers.DATE_SENT), 0);
        if (dateSent > 0) values.put(Telephony.BaseMmsColumns.DATE_SENT, dateSent);
        values.put(Telephony.BaseMmsColumns.MESSAGE_BOX, msgBox);
        values.put(Telephony.BaseMmsColumns.READ, markAsRead ? 1 : (int) toLong(Headers.get(message, Headers.READ), 1));
        values.put(Telephony.BaseMmsColumns.SEEN, 1);
        int mType = (int) toLong(Headers.get(message, Headers.TYPE), -1);
        if (mType <= 0) {
            mType = msgBox == Telephony.BaseMmsColumns.MESSAGE_BOX_SENT ? M_TYPE_SEND_REQ : M_TYPE_RETRIEVE_CONF;
        }
        values.put(Telephony.BaseMmsColumns.MESSAGE_TYPE, mType);
        final String ctT = Headers.get(message, Headers.CT_T);
        values.put(Telephony.BaseMmsColumns.CONTENT_TYPE, TextUtils.isEmpty(ctT) ? MULTIPART_RELATED : ctT);
        values.put(Telephony.BaseMmsColumns.MMS_VERSION, MMS_VERSION);
        final String trId = Headers.get(message, Headers.TR_ID);
        if (!TextUtils.isEmpty(trId)) values.put(Telephony.BaseMmsColumns.TRANSACTION_ID, trId);
        final String mId = Headers.get(message, Headers.M_ID);
        if (!TextUtils.isEmpty(mId)) values.put(Telephony.BaseMmsColumns.MESSAGE_ID, mId);
        final List<String> subject = MmsAddresses.decodePlain(Headers.get(message, Headers.MMS_SUBJECT));
        if (!subject.isEmpty()) {
            values.put(Telephony.BaseMmsColumns.SUBJECT, subject.get(0));
            values.put(Telephony.BaseMmsColumns.SUBJECT_CHARSET, CHARSET_UTF8);
        }
        values.put(Telephony.BaseMmsColumns.LOCKED, 0);

        final boolean rcs = "1".equals(Headers.get(message, Headers.RCS)) || RcsSupport.isRcsTransactionId(trId);
        return new Parsed(msgBox, dateSeconds, addresses, threadAddresses, values, rcs);
    }

    static int msgBox(Message message) {
        final long box = toLong(Headers.get(message, Headers.MSG_BOX), -1);
        if (box > 0) return (int) box;
        // legacy backups: derive from the PDU message type
        final long mType = toLong(Headers.get(message, Headers.TYPE), -1);
        if (mType == M_TYPE_SEND_REQ) return Telephony.BaseMmsColumns.MESSAGE_BOX_SENT;
        return Telephony.BaseMmsColumns.MESSAGE_BOX_INBOX;
    }

    private long getThreadId(Set<String> addresses) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Telephony.Threads.getOrCreateThreadId(context, addresses);
        }
        // the multi-recipient overload only exists since API 23; before that only 1:1 threads
        // can be located reliably
        if (addresses.size() == 1) {
            final Long id = new ThreadHelper().getThreadId(context, addresses.iterator().next());
            return id == null ? -1 : id;
        }
        return -1;
    }

    private boolean exists(Parsed parsed, long threadId) {
        Cursor c = resolver.query(MMS_URI, new String[] { Telephony.BaseMmsColumns._ID },
                "date = ? AND msg_box = ? AND thread_id = ?",
                new String[] {
                        String.valueOf(parsed.dateSeconds),
                        String.valueOf(parsed.msgBox),
                        String.valueOf(threadId) },
                null);
        if (c == null) return false;
        try {
            return c.getCount() > 0;
        } finally {
            c.close();
        }
    }

    private void insertAddresses(Uri msgUri, List<MmsAddresses.Entry> addresses) {
        final Uri addrUri = Uri.withAppendedPath(msgUri, "addr");
        for (MmsAddresses.Entry e : addresses) {
            if (e.type <= 0) continue;
            ContentValues v = new ContentValues();
            v.put(Telephony.Mms.Addr.ADDRESS, e.address);
            v.put(Telephony.Mms.Addr.TYPE, e.type);
            v.put(Telephony.Mms.Addr.CHARSET, CHARSET_UTF8);
            resolver.insert(addrUri, v);
        }
    }

    /** @return number of binary attachments written */
    private int insertParts(Uri msgUri, Part root) throws MessagingException, IOException {
        final List<Part> leaves = new ArrayList<Part>();
        collectLeaves(root, leaves);
        final Uri partsUri = Uri.withAppendedPath(msgUri, "part");
        int seq = 0;
        int attachments = 0;
        for (Part part : leaves) {
            final String mimeType = part.getMimeType() == null ? "application/octet-stream" :
                    part.getMimeType().toLowerCase(Locale.ENGLISH);
            final String fileName = fileName(part);
            final boolean isText = mimeType.startsWith("text/") && !isAttachment(part);

            ContentValues v = new ContentValues();
            v.put(Telephony.Mms.Part.SEQ, seq++);
            v.put(Telephony.Mms.Part.CONTENT_TYPE, mimeType);
            if (!TextUtils.isEmpty(fileName)) {
                v.put(Telephony.Mms.Part.NAME, fileName);
                v.put(Telephony.Mms.Part.CONTENT_LOCATION, fileName);
                v.put(Telephony.Mms.Part.CONTENT_ID, "<" + fileName + ">");
            }

            if (isText) {
                v.put(Telephony.Mms.Part.CHARSET, CHARSET_UTF8);
                v.put(Telephony.Mms.Part.TEXT, readText(part.getBody()));
                resolver.insert(partsUri, v);
            } else {
                final Uri partUri = resolver.insert(partsUri, v);
                if (partUri == null) throw new IOException("part insert failed for " + msgUri);
                writeBinary(part.getBody(), partUri);
                attachments++;
            }
        }
        return attachments;
    }

    @VisibleForTesting
    static void collectLeaves(@NonNull Part part, List<Part> out) {
        final Body body = part.getBody();
        if (body instanceof Multipart) {
            Multipart mp = (Multipart) body;
            for (int i = 0; i < mp.getCount(); i++) {
                collectLeaves(mp.getBodyPart(i), out);
            }
        } else if (body != null) {
            out.add(part);
        }
    }

    private static boolean isAttachment(Part part) throws MessagingException {
        final String[] disposition = part.getHeader(MimeHeader.HEADER_CONTENT_DISPOSITION);
        return disposition.length > 0 && disposition[0].toLowerCase(Locale.ENGLISH).startsWith("attachment");
    }

    private static @Nullable String fileName(Part part) throws MessagingException {
        final String[] disposition = part.getHeader(MimeHeader.HEADER_CONTENT_DISPOSITION);
        String name = null;
        if (disposition.length > 0) {
            name = MimeUtility.getHeaderParameter(MimeUtility.unfoldAndDecode(disposition[0]), "filename");
        }
        if (TextUtils.isEmpty(name) && part.getContentType() != null) {
            name = MimeUtility.getHeaderParameter(MimeUtility.unfoldAndDecode(part.getContentType()), "name");
        }
        return decodeRfc2231(name);
    }

    /** Attachment writes {@code filename*=UTF-8''...} for non-ASCII names. */
    @VisibleForTesting
    static @Nullable String decodeRfc2231(@Nullable String value) {
        if (value == null) return null;
        final int i = value.indexOf("''");
        if (i <= 0 || !value.substring(0, i).matches("[A-Za-z0-9_\\-]+")) return value;
        try {
            return java.net.URLDecoder.decode(value.substring(i + 2).replace("+", "%2B"), value.substring(0, i));
        } catch (Exception e) {
            return value;
        }
    }

    private static String readText(Body body) throws MessagingException, IOException {
        InputStream in = MimeUtility.decodeBody(body);
        if (in == null) return "";
        try {
            return IOUtils.toString(in, "UTF-8");
        } finally {
            in.close();
        }
    }

    private void writeBinary(Body body, Uri partUri) throws MessagingException, IOException {
        InputStream in = MimeUtility.decodeBody(body);
        if (in == null) throw new IOException("no data for " + partUri);
        OutputStream out = resolver.openOutputStream(partUri);
        if (out == null) {
            in.close();
            throw new IOException("cannot open " + partUri);
        }
        try {
            IOUtils.copy(in, out);
        } finally {
            in.close();
            out.close();
        }
    }

    private static long toLong(@Nullable String s, long fallback) {
        if (s == null) return fallback;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
