package sms.backup.plus.mail;

import android.provider.Telephony;

import com.fsck.k9.mail.MessagingException;
import com.fsck.k9.mail.Part;
import com.fsck.k9.mail.internet.MimeBodyPart;
import com.fsck.k9.mail.internet.MimeMessage;
import com.fsck.k9.mail.internet.MimeMultipart;
import com.fsck.k9.mail.internet.TextBody;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import sms.backup.plus.MmsConsts;

import static com.google.common.truth.Truth.assertThat;
import static com.fsck.k9.mail.internet.MimeMessageHelper.setBody;

@RunWith(RobolectricTestRunner.class)
public class MmsRestorerTest {

    private static final String TR_ID = "proto:CiQKImNvbS5nb29nbGUuYW5kcm9pZC5hcHBzLm1lc3NhZ2luZy4=";

    private MimeMessage v3GroupMessage() throws MessagingException {
        MimeMessage msg = new MimeMessage();
        msg.setHeader(Headers.DATATYPE, "MMS");
        msg.setHeader(Headers.DATE, "1733700000");
        msg.setHeader(Headers.TYPE, "132");
        msg.setHeader(Headers.READ, "0");
        msg.setHeader(Headers.MSG_BOX, "1");
        msg.setHeader(Headers.TR_ID, TR_ID);
        msg.setHeader(Headers.CT_T, "image/jpeg");
        msg.setHeader(Headers.MMS_ADDRESSES, MmsAddresses.encode(Arrays.asList(
                new MmsAddresses.Entry(MmsAddresses.FROM, "+15550001111"),
                new MmsAddresses.Entry(MmsAddresses.TO, "+15550002222"),
                new MmsAddresses.Entry(MmsAddresses.TO, "+15550009999"))));
        msg.setHeader(Headers.THREAD_ADDRESSES, MmsAddresses.encodePlain(Arrays.asList(
                "+15550001111", "+15550002222")));
        return msg;
    }

    @Test public void shouldRoundTripAddresses() {
        List<MmsAddresses.Entry> entries = Arrays.asList(
                new MmsAddresses.Entry(137, "+1 (555) 000-1111"),
                new MmsAddresses.Entry(151, "someone@rcs.google.com"),
                new MmsAddresses.Entry(151, "a,b:c"));
        assertThat(MmsAddresses.decode(MmsAddresses.encode(entries))).isEqualTo(entries);
        assertThat(MmsAddresses.decode(null)).isEmpty();
        assertThat(MmsAddresses.decode("garbage, 151:%2B1555")).containsExactly(
                new MmsAddresses.Entry(151, "+1555"));
    }

    @Test public void shouldParseV3Headers() throws Exception {
        MmsRestorer.Parsed parsed = MmsRestorer.parse(v3GroupMessage(), false);
        assertThat(parsed).isNotNull();
        assertThat(parsed.msgBox).isEqualTo(Telephony.BaseMmsColumns.MESSAGE_BOX_INBOX);
        assertThat(parsed.dateSeconds).isEqualTo(1733700000L);
        assertThat(parsed.rcs).isTrue();
        assertThat(parsed.addresses).hasSize(3);
        // thread participants come from the thread header, not from the addr rows (which include self)
        assertThat(parsed.threadAddresses).containsExactly("+15550001111", "+15550002222");
        assertThat(parsed.values.getAsString(Telephony.BaseMmsColumns.TRANSACTION_ID)).isEqualTo(TR_ID);
        assertThat(parsed.values.getAsString(Telephony.BaseMmsColumns.CONTENT_TYPE)).isEqualTo("image/jpeg");
        assertThat(parsed.values.getAsInteger(Telephony.BaseMmsColumns.READ)).isEqualTo(0);
        assertThat(parsed.values.getAsInteger(Telephony.BaseMmsColumns.MESSAGE_TYPE)).isEqualTo(132);
    }

    @Test public void shouldMarkAsReadWhenRequested() throws Exception {
        MmsRestorer.Parsed parsed = MmsRestorer.parse(v3GroupMessage(), true);
        assertThat(parsed.values.getAsInteger(Telephony.BaseMmsColumns.READ)).isEqualTo(1);
    }

    @Test public void shouldParseLegacySentMessage() throws Exception {
        MimeMessage msg = new MimeMessage();
        msg.setHeader(Headers.DATATYPE, "MMS");
        msg.setHeader(Headers.DATE, "1600000000");
        msg.setHeader(Headers.TYPE, "128");
        msg.setHeader(Headers.ADDRESS, "+15550003333");

        MmsRestorer.Parsed parsed = MmsRestorer.parse(msg, false);
        assertThat(parsed.msgBox).isEqualTo(Telephony.BaseMmsColumns.MESSAGE_BOX_SENT);
        assertThat(parsed.rcs).isFalse();
        assertThat(parsed.threadAddresses).containsExactly("+15550003333");
        assertThat(parsed.addresses).containsExactly(
                new MmsAddresses.Entry(MmsAddresses.FROM, MmsConsts.INSERT_ADDRESS_TOKEN),
                new MmsAddresses.Entry(MmsAddresses.TO, "+15550003333")).inOrder();
        assertThat(parsed.values.getAsString(Telephony.BaseMmsColumns.CONTENT_TYPE))
                .isEqualTo("application/vnd.wap.multipart.related");
    }

    @Test public void shouldParseLegacyReceivedMessage() throws Exception {
        MimeMessage msg = new MimeMessage();
        msg.setHeader(Headers.DATATYPE, "MMS");
        msg.setHeader(Headers.DATE, "1600000000");
        msg.setHeader(Headers.TYPE, "132");
        msg.setHeader(Headers.ADDRESS, "+15550004444");

        MmsRestorer.Parsed parsed = MmsRestorer.parse(msg, false);
        assertThat(parsed.msgBox).isEqualTo(Telephony.BaseMmsColumns.MESSAGE_BOX_INBOX);
        assertThat(parsed.threadAddresses).containsExactly("+15550004444");
    }

    @Test public void shouldNeverRestoreIntoOutboxOrDrafts() throws Exception {
        MimeMessage msg = v3GroupMessage();
        msg.setHeader(Headers.MSG_BOX, String.valueOf(Telephony.BaseMmsColumns.MESSAGE_BOX_OUTBOX));
        assertThat(MmsRestorer.parse(msg, false)).isNull();
        msg.setHeader(Headers.MSG_BOX, String.valueOf(Telephony.BaseMmsColumns.MESSAGE_BOX_DRAFTS));
        assertThat(MmsRestorer.parse(msg, false)).isNull();
    }

    @Test public void shouldSkipMessagesWithoutAddresses() throws Exception {
        MimeMessage msg = new MimeMessage();
        msg.setHeader(Headers.DATATYPE, "MMS");
        msg.setHeader(Headers.DATE, "1600000000");
        assertThat(MmsRestorer.parse(msg, false)).isNull();
    }

    @Test public void shouldCollectTextAndAttachmentParts() throws Exception {
        MimeMessage msg = v3GroupMessage();
        MimeMultipart body = MimeMultipart.newInstance();
        body.addBodyPart(new MimeBodyPart(new TextBody("hello"), "text/plain"));
        body.addBodyPart(Attachment.createPartFromUri(null, android.net.Uri.parse("content://mms/part/1"),
                "IMG_0001.jpg", "image/jpeg"));
        setBody(msg, body);

        List<Part> leaves = new ArrayList<Part>();
        MmsRestorer.collectLeaves(msg, leaves);
        assertThat(leaves).hasSize(2);
        assertThat(leaves.get(0).getMimeType()).isEqualTo("text/plain");
        assertThat(leaves.get(1).getMimeType()).isEqualTo("image/jpeg");
    }

    @Test public void shouldDecodeRfc2231FileNames() {
        assertThat(MmsRestorer.decodeRfc2231("UTF-8''caf%C3%A9.jpg")).isEqualTo("café.jpg");
        assertThat(MmsRestorer.decodeRfc2231("plain.jpg")).isEqualTo("plain.jpg");
        assertThat(MmsRestorer.decodeRfc2231(null)).isNull();
    }
}
