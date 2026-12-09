package sms.backup.plus.mail;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.Telephony;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;

import com.fsck.k9.mail.Address;
import com.fsck.k9.mail.BodyPart;
import com.fsck.k9.mail.MessagingException;
import com.fsck.k9.mail.internet.MimeBodyPart;
import com.fsck.k9.mail.internet.TextBody;
import sms.backup.plus.Consts;
import sms.backup.plus.MmsConsts;
import sms.backup.plus.preferences.AddressStyle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static sms.backup.plus.App.LOCAL_LOGV;
import static sms.backup.plus.App.TAG;
import static sms.backup.plus.Consts.MMS_PART;

class MmsSupport {

    private final PersonLookup personLookup;
    private final ContentResolver resolver;

    MmsSupport(@NonNull ContentResolver resolver, @NonNull PersonLookup personLookup) {
        this.resolver = resolver;
        this.personLookup = personLookup;
    }

    static class MmsDetails {
        public final boolean inbound;
        public final PersonRecord sender;
        public final List<PersonRecord> recipients;
        public final List<String> rawAddresses;

        public MmsDetails(boolean inbound,
                          PersonRecord sender,
                          @NonNull List<PersonRecord> recipients,
                          List<String> rawAddresses) {

            this.inbound = inbound;
            this.sender = sender;
            this.recipients = recipients;
            this.rawAddresses = rawAddresses;
        }

        public boolean isEmpty() {
            return recipients.isEmpty();
        }

        public PersonRecord getSender() {
            return sender;
        }

        public List<PersonRecord> getRecipients() {
            return recipients;
        }

        public Address[] getRecipientAddresses(AddressStyle style) {
            List<Address> recipientAddresses = new ArrayList<>(recipients.size());
            for (PersonRecord recipient : recipients) {
                recipientAddresses.add(recipient.getAddress(style));
            }

            return recipientAddresses.toArray(new Address[0]);
        }

        public PersonRecord getRecipient() {
            return recipients.get(0);
        }

        public String getFirstRawAddress() {
            if (rawAddresses.size() == 0) {
                return  "Unknown";
            }

            return rawAddresses.get(0);
        }
    }

    public MmsDetails getDetails(Uri mmsUri, AddressStyle style, Map<String, String> msgMap) {

        Cursor cursor = resolver.query(Uri.withAppendedPath(mmsUri, "addr"), null, null, null, null);

        boolean inbound = true;
        List<PersonRecord> recipients = new ArrayList<PersonRecord>();
        PersonRecord sender = null;

        List<String> rawAddresses = new ArrayList<>();

        while (cursor != null && cursor.moveToNext()) {
            final String address = cursor.getString(cursor.getColumnIndex("address"));

            rawAddresses.add(address);

            // https://stackoverflow.com/questions/52186442/how-to-get-phone-numbers-of-mms-group-conversation-participants
            String PduHeadersFROM  = "137";
            String PduHeadersTO  = "151";
            String PduHeadersCC  = "130"; // https://android.googlesource.com/platform/frameworks/opt/mms/+/4bfcd8501f09763c10255442c2b48fad0c796baa/src/java/com/google/android/mms/pdu/PduHeaders.java

            String type = cursor.getString(cursor.getColumnIndex("type"));
            if (type.equals(PduHeadersFROM)) {
                PersonRecord record = personLookup.lookupPerson(address);
                sender = record;
            } else if (type.equals(PduHeadersTO) || type.equals(PduHeadersCC)) {
                PersonRecord record = personLookup.lookupPerson(address);
                recipients.add(record);
            } else {
                Log.w(TAG, "New logic for to/from did not work, falling back to old logic");

                if (MmsConsts.INSERT_ADDRESS_TOKEN.equals(address)) {
                    inbound = false; // probably not the best way to determine if a message is inbound or outbound (legacy logic)
                } else {
                    PersonRecord record = personLookup.lookupPerson(address);
                    recipients.add(record);
                }
            }
        }
        if (cursor != null) cursor.close();

        // If neither of these are true, then the legacy logic will give us a fallback value.
        if (Integer.parseInt(msgMap.get(Telephony.BaseMmsColumns.MESSAGE_BOX)) == Telephony.BaseMmsColumns.MESSAGE_BOX_INBOX) {
            inbound = true;
        } else if (Integer.parseInt(msgMap.get(Telephony.BaseMmsColumns.MESSAGE_BOX)) == Telephony.BaseMmsColumns.MESSAGE_BOX_SENT) {
            inbound = false;
        }

        // Strip recipient if it's also the sender. Ensures that incoming messages in RCS threads
        // between 2 people don't include your own phone number, so that the thread doesn't get split.
        if (sender != null) {
            List<PersonRecord> recipientsWithoutSender = new ArrayList<>();

            for (PersonRecord recipient : recipients) {
                if (!recipient.getId().equals(sender.getId())) {
                    recipientsWithoutSender.add(recipient);
                }
            }

            recipients = recipientsWithoutSender;
        }

        // Inbound 1:1 RCS rows written by Google Messages can carry only a FROM address. Without
        // this they would have no recipients and be skipped by the backup.
        if (recipients.isEmpty() && inbound && sender != null) {
            recipients.add(sender);
        }

        return new MmsDetails(inbound, sender, recipients, rawAddresses);
    }

    /** All rows of the addr table of an MMS, raw and in table order. */
    public List<MmsAddresses.Entry> getAddressEntries(Uri mmsUri) {
        List<MmsAddresses.Entry> entries = new ArrayList<MmsAddresses.Entry>();
        Cursor cursor = resolver.query(Uri.withAppendedPath(mmsUri, "addr"),
                new String[] { Telephony.Mms.Addr.ADDRESS, Telephony.Mms.Addr.TYPE }, null, null, null);
        if (cursor == null) return entries;
        try {
            while (cursor.moveToNext()) {
                final String address = cursor.getString(0);
                if (address == null) continue;
                int type;
                try {
                    type = cursor.getInt(1);
                } catch (RuntimeException e) {
                    type = MmsAddresses.NO_TYPE;
                }
                entries.add(new MmsAddresses.Entry(type, address));
            }
        } finally {
            cursor.close();
        }
        return entries;
    }

    /**
     * The raw addresses of the conversation a message belongs to (excluding the user), taken from
     * the thread's canonical addresses. These are exactly what
     * {@link Telephony.Threads#getOrCreateThreadId(android.content.Context, java.util.Set)}
     * needs on restore to put the message back into the same conversation.
     */
    public List<String> getThreadAddresses(String threadId) {
        List<String> addresses = new ArrayList<String>();
        if (TextUtils.isEmpty(threadId)) return addresses;
        String recipientIds = null;
        Cursor c = null;
        try {
            c = resolver.query(THREADS_URI, new String[] { "recipient_ids" },
                    "_id = ?", new String[] { threadId }, null);
            if (c != null && c.moveToFirst()) recipientIds = c.getString(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not query thread " + threadId, e);
        } finally {
            if (c != null) c.close();
        }
        if (TextUtils.isEmpty(recipientIds)) return addresses;

        for (String id : recipientIds.trim().split("\\s+")) {
            Cursor a = null;
            try {
                a = resolver.query(Uri.withAppendedPath(CANONICAL_ADDRESS_URI, id), null, null, null, null);
                if (a != null && a.moveToFirst()) {
                    int idx = a.getColumnIndex("address");
                    String address = a.getString(idx >= 0 ? idx : 0);
                    if (!TextUtils.isEmpty(address)) addresses.add(address);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "could not resolve canonical address " + id, e);
            } finally {
                if (a != null) a.close();
            }
        }
        return addresses;
    }

    private static final Uri THREADS_URI = Uri.parse("content://mms-sms/conversations?simple=true");
    private static final Uri CANONICAL_ADDRESS_URI = Uri.parse("content://mms-sms/canonical-address");

    public List<BodyPart> getMMSBodyParts(final Uri uriPart) throws MessagingException {
        final List<BodyPart> parts = new ArrayList<BodyPart>();
        Cursor curPart = resolver.query(uriPart, null, null, null, null);

        // _id, mid, seq, ct, name, chset, cd, fn, cid, cl, ctt_s, ctt_t, _data, text
        while (curPart != null && curPart.moveToNext()) {
            final String id = curPart.getString(curPart.getColumnIndex("_id"));
            final String contentType = curPart.getString(curPart.getColumnIndex("ct"));
            final String fileName = curPart.getString(curPart.getColumnIndex("cl"));
            final String text = curPart.getString(curPart.getColumnIndex("text"));

            if (LOCAL_LOGV) {
                Log.v(TAG, String.format(Locale.ENGLISH, "processing part %s, name=%s (%s)", id,
                        fileName, contentType));
            }

            if (!TextUtils.isEmpty(contentType) && contentType.startsWith("text/") && !TextUtils.isEmpty(text)) {
                // text
                parts.add(new MimeBodyPart(new TextBody(text), contentType));
            } else //noinspection StatementWithEmptyBody
                if ("application/smil".equalsIgnoreCase(contentType)) {
                    // silently ignore SMIL stuff
                } else {
                    // attach everything else
                    final Uri partUri = Uri.withAppendedPath(Consts.MMS_PROVIDER, MMS_PART + "/" + id);
                    parts.add(Attachment.createPartFromUri(resolver, partUri, fileName, contentType));
                }
        }

        if (curPart != null) curPart.close();
        return parts;
    }
}
