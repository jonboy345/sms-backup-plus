package sms.backup.plus.mail;

import android.provider.Telephony;
import androidx.annotation.Nullable;

import java.util.Map;

/**
 * Android has no public API for RCS. Google Messages mirrors RCS chats (including end-to-end
 * encrypted ones, after on-device decryption) into the telephony provider as MMS rows, marking
 * them with a {@code proto:<base64>} transaction id that carries the RCS conversation metadata
 * (group id, conference URI, conversation UUID). Backing up and restoring that row verbatim,
 * including tr_id, is what lets Google Messages put a restored message back into the right
 * RCS conversation when it re-syncs from the telephony provider.
 */
public final class RcsSupport {
    public static final String GOOGLE_MESSAGES = "com.google.android.apps.messaging";
    static final String PROTO_PREFIX = "proto:";

    private RcsSupport() {}

    public static boolean isRcsTransactionId(@Nullable String trId) {
        return trId != null && trId.startsWith(PROTO_PREFIX);
    }

    static boolean isRcs(Map<String, String> msgMap) {
        if (isRcsTransactionId(msgMap.get(Telephony.BaseMmsColumns.TRANSACTION_ID))) return true;
        // RCS rows written by Google Messages use plain content types (text/plain, image/jpeg)
        // instead of the MMS multipart types
        final String ctT = msgMap.get(Telephony.BaseMmsColumns.CONTENT_TYPE);
        return GOOGLE_MESSAGES.equals(msgMap.get(Telephony.BaseMmsColumns.CREATOR))
                && ctT != null && !ctT.startsWith("application/vnd.wap.multipart");
    }
}
