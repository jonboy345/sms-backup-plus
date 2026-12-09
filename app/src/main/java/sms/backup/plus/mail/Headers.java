package sms.backup.plus.mail;

import androidx.annotation.Nullable;
import com.fsck.k9.mail.Message;

public final class Headers {
    // private headers
    static final String ID             = "X-smssync-id";
    static final String ADDRESS        = "X-smssync-address";
    /** {@link DataType} SMS, MMS, CALLLOG */
    static final String DATATYPE       = "X-smssync-datatype";
    /** Subtype, value is datatype specific  */
    public static final String TYPE           = "X-smssync-type";
    public static final String DATE           = "X-smssync-date";
    static final String THREAD_ID      = "X-smssync-thread";
    static final String READ           = "X-smssync-read";
    static final String STATUS         = "X-smssync-status";
    static final String PROTOCOL       = "X-smssync-protocol";
    static final String SERVICE_CENTER = "X-smssync-service_center";
    static final String BACKUP_TIME    = "X-smssync-backup-time";
    public static final String VERSION        = "X-smssync-version";
    public static final String DURATION       = "X-smssync-duration";

    // MMS / RCS restore metadata (added in backup format v3)
    /** Telephony.Mms.MESSAGE_BOX (1 = inbox, 2 = sent) */
    static final String MSG_BOX        = "X-smssync-msg-box";
    /** Raw addr table rows, see {@link MmsAddresses} */
    static final String MMS_ADDRESSES  = "X-smssync-mms-addresses";
    /** Raw participants of the conversation thread (excluding self), see {@link MmsAddresses} */
    static final String THREAD_ADDRESSES = "X-smssync-thread-addresses";
    /** Telephony.Mms.TRANSACTION_ID; Google Messages stores RCS metadata here ("proto:...") */
    static final String TR_ID          = "X-smssync-tr-id";
    /** Telephony.Mms.MESSAGE_ID */
    static final String M_ID           = "X-smssync-m-id";
    /** Telephony.Mms.CONTENT_TYPE */
    static final String CT_T           = "X-smssync-ct-t";
    /** Telephony.Mms.SUBJECT, url-encoded */
    static final String MMS_SUBJECT    = "X-smssync-mms-subject";
    static final String DATE_SENT      = "X-smssync-date-sent";
    /** Package that wrote the row (Telephony.Mms.CREATOR) */
    static final String CREATOR        = "X-smssync-creator";
    /** "1" if the message is an RCS message mirrored into the telephony provider */
    static final String RCS            = "X-smssync-rcs";

    // standard headers
    static final String REFERENCES = "References";
    static final String MESSAGE_ID = "Message-ID";

    private Headers() {}

    public static @Nullable String get(Message msg, String header) {
        final String[] headers = msg.getHeader(header);
        if (headers.length > 0) {
            return headers[0];
        } else {
            return null;
        }
    }
}
